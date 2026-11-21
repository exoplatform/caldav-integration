/*
 * Copyright (C) 2026 eXo Platform SAS.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.exoplatform.caldav.service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import org.exoplatform.agenda.model.RemoteProvider;
import org.exoplatform.agenda.service.AgendaRemoteEventService;
import org.exoplatform.agenda.service.AgendaUserSettingsService;
import org.exoplatform.caldav.client.CalDavException;
import org.exoplatform.caldav.client.CalDavProviderMissingException;
import org.exoplatform.caldav.client.GuardedHttpClient;
import org.exoplatform.caldav.model.CaldavManagedRefusal;
import org.exoplatform.caldav.model.CaldavProbeResult;
import org.exoplatform.caldav.model.CaldavRelayRequest;
import org.exoplatform.caldav.model.CaldavRelayedResponse;
import org.exoplatform.caldav.model.CaldavServer;
import org.exoplatform.caldav.model.CaldavUserSetting;
import org.exoplatform.caldav.service.CaldavConnectorService;
import org.exoplatform.caldav.provider.CaldavCredentialsResolver;
import org.exoplatform.caldav.storage.CaldavConnectorStorage;
import org.exoplatform.commons.exception.ObjectNotFoundException;
import org.exoplatform.services.connector.credentials.ConnectorTargetRefusedException;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;
import org.exoplatform.social.core.identity.model.Identity;
import org.exoplatform.social.core.identity.provider.OrganizationIdentityProvider;
import org.exoplatform.social.core.manager.IdentityManager;

/**
 * The server-side DAV relay: the browser addresses declared CalDAV servers
 * through {@code /caldav/rest/dav/{serverId}/**} and this service forwards
 * each request to the one host the registry row names, injecting the
 * connected user's stored credentials. This is the piece that removes every
 * reason for the browser to hold a CalDAV password or to reach a CalDAV
 * origin directly, and it holds the whole security posture of the relay:
 * <ul>
 * <li><b>SSRF boundary</b> — the target host comes only from the
 * administrator-managed registry ({@link CaldavServerService}); the client
 * chooses a {@code serverId} and a path on that host, never a URL. An
 * unknown, inactive or non-registry target is refused, not forwarded, and the
 * refusal happens before any socket is opened.</li>
 * <li><b>Credential custody</b> — the credentials are produced by the provider
 * the server row is configured with ({@link CaldavCredentialsResolver}) and
 * injected here, never assembled from anything this class holds; any
 * Authorization or Cookie header the browser sends is dropped. Nothing
 * auth-shaped is ever logged. The one exception is {@code probeAccount}, which
 * tries a credential pair typed in the connect drawer — material no provider
 * can produce, because nothing stores it yet.</li>
 * <li><b>Method and header allow-lists</b> — only the DAV verbs and headers
 * the shipped connector actually issues pass through; everything else is
 * attack surface and is refused or dropped.</li>
 * <li><b>Per-server namespace</b> — responses advertise hrefs rooted at the
 * upstream host's own path space (BlueMind roots everything at {@code /dav/});
 * they are rewritten under the relay prefix of that one server, so two
 * servers can both advertise {@code /dav/} without colliding — the collision
 * a dev rig previously papered over with nginx {@code sub_filter}.</li>
 * </ul>
 */
@Service
public class CaldavRelayService {

  /** Message code for a relay request naming a method outside the allow-list. */
  public static final String        METHOD_NOT_ALLOWED_MESSAGE   = "caldav.relay.methodNotAllowed";

  /** Message code for a relay path that is not a plain DAV resource path. */
  public static final String        INVALID_PATH_MESSAGE         = "caldav.relay.invalidPath";

  /** Message code for a user with no stored CalDAV credentials. */
  public static final String        NOT_CONNECTED_MESSAGE        = "caldav.relay.notConnected";

  /** Message code for a target server declared but deactivated. */
  public static final String        SERVER_INACTIVE_MESSAGE      = "caldav.relay.serverInactive";

  /** Message code for a target that is not the server the account is connected to. */
  public static final String        SERVER_MISMATCH_MESSAGE      = "caldav.relay.serverMismatch";

  /** Message code for an upstream response larger than the configured cap. */
  public static final String        RESPONSE_TOO_LARGE_MESSAGE   = "caldav.relay.responseTooLarge";

  /** Message code for a probe request missing its credentials. */
  public static final String        PROBE_CREDENTIALS_MESSAGE    = "caldav.probe.credentialsMandatory";

  /** The one-click path refusing a connector that does expect the user to type something. */
  public static final String        PROVIDER_ASKS_MESSAGE         = "caldav.connect.providerAsksTheUser";

  /** The one-click path refusing a connector whose provider cannot name the account. */
  public static final String        PROVIDER_NAMES_NOBODY_MESSAGE = "caldav.connect.providerNamesNobody";

  /** The one-click path refusing a server whose connector agenda has switched off. */
  public static final String        PROVIDER_DISABLED_MESSAGE     = "caldav.relay.providerDisabled";

  /**
   * Response header carrying the relay's own machine-readable outcome code,
   * so the browser can tell a relay refusal (or a translated upstream
   * credential rejection) from the same status genuinely answered by the
   * upstream server, which always arrives without this header.
   */
  public static final String        RELAY_CODE_HEADER            = "x-caldav-relay-code";

  /**
   * The DAV verbs the relay forwards: exactly what the shipped browser
   * connector issues — PROPFIND (discovery, calendar and ETag listings),
   * REPORT (calendar-query/multiget reads), GET (single-object read before a
   * conditional write), PUT (create/update of an ICS object), DELETE (object
   * removal), MKCALENDAR (mirror-calendar creation) — plus OPTIONS and HEAD,
   * read-only capability probes some clients open with. Deliberately absent:
   * PROPPATCH, POST, COPY, MOVE, LOCK, UNLOCK, MKCOL — no current flow sends
   * them, so relaying them would be pure attack surface; the sync engine
   * that may need PROPPATCH later talks to servers directly, not through
   * this relay.
   * <p>
   * Public because it is the single source of truth two gates read: this
   * service's own 405 refusal, and the webapp's Spring Security
   * {@code StrictHttpFirewall}, whose allowed-method list is built as
   * standard-HTTP ∪ this set (CaldavHttpFirewallConfiguration) — the
   * firewall would otherwise reject every DAV verb as a 400 before the
   * dispatcher ever saw it. Sharing the constant means a verb added here is
   * automatically admitted by the firewall, and a verb only the firewall
   * admits (the standard ones the admin REST needs) still meets this
   * service's 405 on the relay path.
   */
  public static final Set<String>   ALLOWED_METHODS              =
                                                    Set.of("OPTIONS", "HEAD", "GET", "PROPFIND", "REPORT", "PUT", "DELETE",
                                                           "MKCALENDAR");

  /**
   * The Content-Type header name, in the lower-case form both allow-lists and
   * the header lookups use: header names are case-insensitive, and the relay
   * normalises them once on the way in so every comparison here is exact.
   */
  private static final String       CONTENT_TYPE_HEADER          = "content-type";

  /**
   * Request headers forwarded to the upstream server: Depth scopes PROPFIND
   * and REPORT; Content-Type distinguishes the XML request bodies from
   * text/calendar PUTs; If-Match and If-None-Match carry the connector's
   * conditional-write discipline (every PUT is conditional, a lost
   * precondition must surface as 412); Accept and Prefer are harmless
   * negotiation. Everything else — Authorization, Cookie, Origin, Referer,
   * the sec-* family — is dropped: the upstream must see the relay's own
   * credentials and nothing of the user's eXo session or browser context.
   */
  private static final Set<String>  FORWARDED_REQUEST_HEADERS    =
                                                              Set.of("depth", CONTENT_TYPE_HEADER, "if-match", "if-none-match",
                                                                     "accept", "prefer");

  /**
   * Response headers passed back to the browser: Content-Type and ETag drive
   * the connector's parsing and conditional writes; DAV and Allow answer
   * capability probes; Schedule-Tag and Preference-Applied are standard
   * CalDAV answers. Location and Content-Location are also passed, after href
   * rewriting. Never passed: WWW-Authenticate (a Basic challenge on the
   * platform origin would pop the browser's own credentials dialog),
   * Set-Cookie (the upstream must not plant cookies on the eXo origin), and
   * the hop-by-hop family.
   */
  private static final Set<String>  FORWARDED_RESPONSE_HEADERS   =
                                                               Set.of(CONTENT_TYPE_HEADER, "etag", "dav", "allow", "schedule-tag",
                                                                      "preference-applied");

  /** Response headers passed back after being rewritten into relay space. */
  private static final Set<String>  REWRITTEN_RESPONSE_HEADERS   = Set.of("location", "content-location");

  /**
   * One DAV href element with its text content, whatever namespace prefix the
   * server chose ({@code <D:href>}, {@code <d:href>}, {@code <href>}...).
   * Href content is a plain URI reference — never nested markup — which is
   * what makes a textual rewrite exact where general XML rewriting would not
   * be.
   */
  private static final Pattern      HREF_PATTERN                 =
                                                 Pattern.compile("(<(?:[A-Za-z][\\w.-]*:)?href(?:\\s[^>]*)?>)\\s*([^<]*?)\\s*"
                                                     + "(</(?:[A-Za-z][\\w.-]*:)?href\\s*>)", Pattern.CASE_INSENSITIVE);

  /**
   * The characters a raw DAV resource path may carry: the RFC 3986 path
   * character set, percent-encoding included. Anything else — and any
   * dot-segment — is refused before a URI is even built, so no crafted path
   * can smuggle a different authority or confuse the upstream server.
   */
  private static final Pattern      SAFE_PATH_PATTERN            = Pattern.compile("/[A-Za-z0-9._~%!$&'()*+,;=:@/\\-]*");

  /** Legacy-style property naming the connect timeout, in seconds. */
  private static final String       CONNECT_TIMEOUT_PROPERTY     = "exo.agenda.caldav.relay.connectTimeoutSeconds";

  /** Legacy-style property naming the per-request timeout, in seconds. */
  private static final String       REQUEST_TIMEOUT_PROPERTY     = "exo.agenda.caldav.relay.requestTimeoutSeconds";

  /** Property capping request and response body sizes, in bytes. */
  private static final String       MAX_BODY_BYTES_PROPERTY      = "exo.agenda.caldav.relay.maxBodyBytes";

  private static final int          DEFAULT_CONNECT_TIMEOUT      = 10;

  private static final int          DEFAULT_REQUEST_TIMEOUT      = 30;

  private static final long         DEFAULT_MAX_BODY_BYTES       = 20L * 1024 * 1024;

  private static final String       PROBE_BODY                   =
                                               "<?xml version=\"1.0\"?><propfind xmlns=\"DAV:\"><prop><resourcetype/></prop></propfind>";

  private static final Log          LOG                          = ExoLogger.getLogger(CaldavRelayService.class);

  @Autowired
  private CaldavServerService       caldavServerService;

  @Autowired
  private CaldavConnectorStorage    caldavConnectorStorage;

  @Autowired
  private IdentityManager           identityManager;

  @Autowired
  private CaldavCredentialsResolver caldavCredentialsResolver;

  @Autowired
  private CaldavConnectorService    caldavConnectorService;

  @Autowired
  private AgendaUserSettingsService agendaUserSettingsService;

  @Autowired
  private AgendaRemoteEventService  agendaRemoteEventService;

  @Autowired
  private CaldavManagedModeService  caldavManagedModeService;

  /**
   * The guarded HTTP client, TLS trust from the platform truststore: the
   * address of every connection is judged when it is dialled, and an internal
   * one is refused like an unreachable server. Redirects
   * are NEVER followed: a registered server must not be able to bounce the
   * platform's credentialed requests to another host, so a 3xx passes back
   * to the browser (rewritten) instead of being chased.
   */
  private HttpClient                httpClient;

  private boolean                   closed;

  @Autowired
  private CaldavServerUrlValidator  caldavServerUrlValidator;

  /**
   * The transport, built on first use from the address settings of the
   * declaration check.
   *
   * @return the HTTP client every upstream request is sent on
   * @throws IOException when the service is shut down, as an unreachable server fails
   */
  private synchronized HttpClient transport() throws IOException {
    if (closed) {
      throw new IOException("The relay is shut down");
    }
    if (httpClient == null) {
      httpClient = GuardedHttpClient.fromConfiguration(Duration.ofSeconds(intProperty(CONNECT_TIMEOUT_PROPERTY,
                                                                                      DEFAULT_CONNECT_TIMEOUT)),
                                                       caldavServerUrlValidator.isAllowPrivateAddresses(),
                                                       caldavServerUrlValidator.getAllowedHosts());
    }
    return httpClient;
  }

  /**
   * Releases the connections and the threads of the transport.
   */
  @PreDestroy
  public synchronized void close() {
    closed = true;
    if (httpClient != null) {
      httpClient.close();
      httpClient = null;
    }
  }

  /**
   * The size cap applied to request and response bodies alike, so the REST
   * layer can refuse an oversized upload with the same limit this service
   * enforces on downloads.
   *
   * @return the cap in bytes
   */
  public long getMaxBodyBytes() {
    return longProperty(MAX_BODY_BYTES_PROPERTY, DEFAULT_MAX_BODY_BYTES);
  }

  /**
   * Relays one DAV request of a connected user to the declared server it
   * targets. The target host comes exclusively from the registry row —
   * refused before any I/O when the row is unknown ({@link ObjectNotFoundException}),
   * deactivated, or not the server the user's account is connected to
   * ({@link IllegalAccessException}) — and the stored credentials of the user
   * are injected as Basic auth. Upstream statuses pass through untouched so
   * the browser connector's own DAV logic (207 parsing, 412 conflicts,
   * BlueMind's 500-for-absent-object quirk) keeps holding, with one
   * translation: an upstream 401/407 means the <b>stored</b> credentials are
   * stale, so it becomes a 403 carrying {@code caldav.error.credentials} in
   * the {@value #RELAY_CODE_HEADER} header, never a 401 the platform or the
   * browser could read as an eXo authentication failure.
   *
   * @param relayRequest the request to relay, target named by serverId only
   * @return the upstream response, headers allow-listed, hrefs rewritten
   * @throws ObjectNotFoundException when no registration carries the id
   * @throws IllegalAccessException when the server is deactivated or is not
   *           the one the user's account is connected to
   * @throws IllegalStateException when the user has no stored credentials
   * @throws IllegalArgumentException when the method is outside the
   *           allow-list or the path is not a plain DAV resource path
   */
  public CaldavRelayedResponse relay(CaldavRelayRequest relayRequest) throws ObjectNotFoundException, IllegalAccessException {
    String method = StringUtils.upperCase(relayRequest.getMethod(), Locale.ENGLISH);
    if (method == null || !ALLOWED_METHODS.contains(method)) {
      throw new IllegalArgumentException(METHOD_NOT_ALLOWED_MESSAGE);
    }
    String davPath = StringUtils.defaultIfBlank(relayRequest.getDavPath(), "/");
    if (!SAFE_PATH_PATTERN.matcher(davPath).matches() || davPath.contains("..")) {
      throw new IllegalArgumentException(INVALID_PATH_MESSAGE);
    }
    CaldavUserSetting setting = getConnectedSetting(relayRequest.getUsername());
    CaldavServer server = resolveAuthorizedServer(relayRequest.getServerId(), setting);
    URI upstreamBase = serverBaseUri(server);
    URI target = URI.create(upstreamBase.getScheme() + "://" + upstreamBase.getRawAuthority() + davPath
        + (StringUtils.isBlank(relayRequest.getQuery()) ? "" : "?" + relayRequest.getQuery()));
    HttpRequest request = buildUpstreamRequest(target,
                                               method,
                                               relayRequest.getHeaders(),
                                               relayRequest.getBody(),
                                               authorization(server, relayRequest.getUsername()));
    // The one retry the credentials contract allows (EXO-89649): a 401 on the
    // provider's material means it went stale - a kept BlueMind session dropped by a
    // BlueMind restart - and the same request, whose body is a replayable byte
    // array, goes out once more on fresh material.
    // Only for a provider that produces its material itself: one carrying what the
    // user typed would hand the same password back, a second refusal against the
    // user's account for nothing.
    boolean refreshable = caldavCredentialsResolver.retriesAfterRefusal(server.getAuthProviderName());
    return execute(request,
                   upstreamBase,
                   relayRequest.getRelayPrefix(),
                   server,
                   relayRequest.getUsername(),
                   !refreshable ? null : () -> {
      caldavCredentialsResolver.invalidate(server.getId(), server.getAuthProviderName(), relayRequest.getUsername());
      return buildUpstreamRequest(target,
                                  method,
                                  relayRequest.getHeaders(),
                                  relayRequest.getBody(),
                                  authorization(server, relayRequest.getUsername()));
    });
  }

  /**
   * Probes a CalDAV account server-side, before anything is stored: the
   * connect drawer sends the typed credentials once, here, instead of the
   * browser probing the CalDAV origin directly — which BlueMind's missing
   * CORS headers made impossible without an nginx front. The probe is a
   * Depth:0 PROPFIND against the declared server's own URL and classifies
   * the answer with the same stable codes the browser probe historically
   * produced. It never stores anything and injects nothing from the user's
   * stored setting: only the typed credentials are tried, only against a
   * registry row.
   *
   * <p>
   * <b>This is the one request a refused connection makes</b> — the drawer
   * stores nothing until this says yes — so it is also the only place a
   * refused connection can be heard from. Every outcome but acceptance is
   * therefore written down here, exactly once per attempt: at warning when
   * somebody other than the person typing has to act (the server unreachable,
   * or answering as something that is not a calendar), at debug when they do
   * not (their own username or password refused, which the drawer already
   * tells them in words). A gateway status is classified as unreachable rather
   * than as "not a CalDAV calendar": a 502 in front of a banned or stopped
   * server used to tell the user their administrator had configured the wrong
   * address (EXO-89806).
   *
   * @param serverId identifier of the declared server, or null for the
   *          resolution fallback (the seed registration)
   * @param username account username to try
   * @param password account password to try
   * @return the classified outcome, never null
   * @throws ObjectNotFoundException when no registration resolves
   * @throws IllegalAccessException when the resolved server is deactivated
   * @throws IllegalArgumentException when the credentials are blank or the
   *           username cannot be part of a URL path
   * @see CaldavProbeResult#SERVER_NOT_USABLE the outcome for a server whose
   *      credentials provider is not installed, answered without probing
   */
  public CaldavProbeResult probeAccount(Long serverId, String username, String password) throws ObjectNotFoundException,
                                                                                         IllegalAccessException {
    if (StringUtils.isBlank(username) || StringUtils.isBlank(password)) {
      throw new IllegalArgumentException(PROBE_CREDENTIALS_MESSAGE);
    }
    if (!username.matches("[A-Za-z0-9._%+@\\-]+")) {
      throw new IllegalArgumentException(PROBE_CREDENTIALS_MESSAGE);
    }
    CaldavServer server = serverId == null ? caldavServerService.resolveServer(null)
                                           : caldavServerService.getServerById(serverId);
    if (server == null) {
      throw new ObjectNotFoundException("No CalDAV server is declared to probe against");
    }
    if (!server.isActive()) {
      throw new IllegalAccessException(SERVER_INACTIVE_MESSAGE);
    }
    if (caldavCredentialsResolver.isProviderMissing(server.getAuthProviderName())) {
      // Typed credentials or not, every conversation with this server goes through
      // its provider, which is not installed: an account stored now would show as
      // connected and never synchronise. Nothing is sent to the server.
      LOG.debug("CalDAV server {} is not usable yet: its credentials provider {} is not installed",
                server.getId(),
                server.getAuthProviderName());
      return new CaldavProbeResult(CaldavProbeResult.SERVER_NOT_USABLE, null);
    }
    return probe(server, username, basicAuth(username, password));
  }

  /**
   * Connects a user to a registration whose provider asks them for nothing, and
   * records it.
   * <p>
   * The verification still happens - with <b>the service account's own material</b>,
   * which is what this connection will use for every later request. Answering
   * "connected" without probing would move the failure of a misconfigured technical
   * account to the first synchronisation, where the user sees an empty calendar and
   * nobody is told why.
   * <p>
   * Nothing is recorded unless the server answered as a calendar: a connection that
   * is stored and does not work is worse than one that was refused, because only the
   * first looks fine on screen.
   *
   * <p>
   * A user managed mode governs may connect the designated registration only (EXO-90836).
   * That connect replaces an account the user has on another server, as the login-time
   * switch does - agenda's record of it removed, its calendars tidied - and is marked as
   * made by managed mode. As the switch does, it asks again right before the write
   * whether managed mode still governs the user with that registration: managed mode
   * turned off, or the user excluded, during the probe records nothing and answers
   * {@link CaldavProbeResult#SUPERSEDED}, so the user's account stays where it is.
   *
   * @param serverId registration to connect to, or null for the legacy one
   * @param exoLogin the eXo login connecting
   * @return the probe outcome; the connection is recorded only on {@link CaldavProbeResult#OK}
   * @throws ObjectNotFoundException when no such registration is declared
   * @throws IllegalAccessException when the registration is deactivated, when agenda has
   *           switched its connector off, or when the provider named no account; a
   *           {@code ManagedConnectionLockedException} when managed mode governs the
   *           user and this is not the designated registration
   */
  public CaldavProbeResult connectThroughProvider(Long serverId, String exoLogin) throws ObjectNotFoundException,
                                                                                  IllegalAccessException {
    Long governing = caldavManagedModeService.checkUserMayChangeConnection(exoLogin, serverId);
    BooleanSupplier stillWanted = governing == null ? () -> true : () -> isStillGovernedBy(exoLogin, governing);
    return connectThroughProvider(serverId, exoLogin, governing != null, governing != null, stillWanted);
  }

  /**
   * Whether managed mode still governs the user with this registration, by the strict
   * verdict the guard reads: a verdict that cannot be read is no longer governing, and
   * the connect that replaces the user's account writes nothing.
   *
   * @param exoLogin the eXo login
   * @param serverId the registration the guard found governing the user
   * @return true when the strict verdict still names that registration
   */
  private boolean isStillGovernedBy(String exoLogin, Long serverId) {
    try {
      return serverId.equals(caldavManagedModeService.governingServerFor(exoLogin));
    } catch (IllegalArgumentException | IllegalStateException e) {
      return false;
    }
  }

  /**
   * Connects a user through the server's provider, as
   * {@link #connectThroughProvider(Long, String)} does, and records who made the
   * connection: managed mode at login, or the user themselves. Only a
   * connection made by managed mode is marked; one the user makes clears the mark, since
   * it is their own choice from then on.
   *
   * <p>
   * The connection is recorded only if {@code stillWanted} still answers true at
   * the moment of the writes. The login-time attachment passes "the user still has
   * no configuration": the probe can take as long as the server's timeout, and a
   * connection the user made in that window is theirs, not something to overwrite.
   *
   * @param serverId the server to connect to, null for the default one
   * @param exoLogin the eXo login connecting
   * @param byManagedMode true when managed mode makes the connection at login
   * @param stillWanted asked once, after a probe that passed and right before
   *          anything is written
   * @return the probe's outcome, or {@link CaldavProbeResult#SUPERSEDED} when the
   *         probe passed and {@code stillWanted} declined the writes; the
   *         connection is recorded only when it is OK
   * @throws ObjectNotFoundException when no server is declared
   * @throws IllegalAccessException when the server is inactive, when agenda has
   *           switched its connector off, or when the provider named no account
   * @throws CalDavProviderMissingException when the server's credentials provider is
   *           not installed; nothing is asked of the provider or the server, and
   *           nothing is recorded
   */
  public CaldavProbeResult connectThroughProvider(Long serverId,
                                                  String exoLogin,
                                                  boolean byManagedMode,
                                                  BooleanSupplier stillWanted) throws ObjectNotFoundException,
                                                                               IllegalAccessException {
    return connectThroughProvider(serverId, exoLogin, byManagedMode, false, stillWanted);
  }

  /**
   * Moves a user managed mode governs from the account they have to the designated
   * registration, at login (EXO-90836): the one-click connect, probed before anything
   * changes, so a refusal leaves the previous account as it was. Once the designated
   * server answered, the previous account is disconnected as the platform disconnects
   * one - agenda's record of it removed, its calendars tidied - and the new one is
   * recorded, marked as made by managed mode.
   *
   * @param serverId the designated registration
   * @param exoLogin the eXo login to move
   * @param stillWanted asked again right before anything is written; false records nothing
   * @return the probe's outcome; the move is made only when it is OK
   * @throws ObjectNotFoundException when no server is declared
   * @throws IllegalAccessException when the server is inactive or its provider disabled
   * @throws CalDavProviderMissingException when the server's credentials provider is
   *           not installed; nothing is changed
   */
  public CaldavProbeResult switchThroughProvider(Long serverId, String exoLogin, BooleanSupplier stillWanted) throws ObjectNotFoundException,
                                                                                                              IllegalAccessException {
    return connectThroughProvider(serverId, exoLogin, true, true, stillWanted);
  }

  /**
   * The one-click connect behind the user's click, the login-time attachment and the
   * login-time switch: the server is probed before anything is written, and only an OK
   * answer records the connection.
   * <p>
   * With {@code replacing}, an account on another server is disconnected once agenda has
   * recorded the new one, the write that can still refuse, and before caldav's: agenda
   * keeps one record per connector, so the previous one is still there when the new one
   * is refused, and the user keeps their account. The writes share no transaction: a
   * failure before the previous account is disconnected leaves agenda's new record beside
   * it; a failure after it leaves that record alone, until the next click or login connects
   * the user again.
   *
   * @param serverId registration to connect to, or null for the legacy one
   * @param exoLogin the eXo login connecting
   * @param byManagedMode whether the connection is marked as made by managed mode
   * @param replacing whether an account the user has on another server is disconnected
   * @param stillWanted asked again right before anything is written; false records nothing
   * @return the probe outcome; the connection is recorded only on {@link CaldavProbeResult#OK}
   * @throws ObjectNotFoundException when no such registration is declared
   * @throws IllegalAccessException when the registration is deactivated or its connector
   *           switched off in agenda
   */
  private CaldavProbeResult connectThroughProvider(Long serverId,
                                                   String exoLogin,
                                                   boolean byManagedMode,
                                                   boolean replacing,
                                                   BooleanSupplier stillWanted) throws ObjectNotFoundException,
                                                                                IllegalAccessException {
    CaldavServer server = serverId == null ? caldavServerService.resolveServer(null)
                                           : caldavServerService.getServerById(serverId);
    if (server == null) {
      throw new ObjectNotFoundException("No CalDAV server is declared to connect to");
    }
    if (!server.isActive()) {
      throw new IllegalAccessException(SERVER_INACTIVE_MESSAGE);
    }
    // Before the provider is asked anything: one that is not installed - an add-on's,
    // not installed or not started yet - would only answer with a failure, and the
    // resolver has said that once for its name.
    if (caldavCredentialsResolver.isProviderMissing(server.getAuthProviderName())) {
      throw CalDavProviderMissingException.named(server.getAuthProviderName());
    }
    // This path exists for the connectors that ask nothing. One that does ask is
    // refused here rather than connected with no credentials at all.
    if (caldavCredentialsResolver.requiresUserAction(server.getAuthProviderName())) {
      throw new IllegalArgumentException(PROVIDER_ASKS_MESSAGE);
    }
    String account = caldavCredentialsResolver.targetAccount(server.getId(), server.getAuthProviderName(), exoLogin);
    if (StringUtils.isBlank(account)) {
      if (byManagedMode) {
        recordManagedRefusal(exoLogin, server.getId(), account);
      }
      throw new IllegalArgumentException(PROVIDER_NAMES_NOBODY_MESSAGE);
    }
    // Agenda keeps its own switch for this connector, in its connector settings,
    // and an administrator can turn it off without touching this registry. Read
    // before anything is probed or written: agenda's record of the connection
    // refuses when it is off, and a refusal after caldav's setting was stored
    // would leave a half-connected account that the login-time attachment's
    // rule 1 then hides for good.
    if (!agendaRemoteProviderEnabled(server.getProviderName())) {
      throw new IllegalAccessException(PROVIDER_DISABLED_MESSAGE);
    }
    CaldavProbeResult outcome = probe(server, account, authorization(server, exoLogin, account, byManagedMode));
    if (CaldavProbeResult.CREDENTIALS.equals(outcome.getResult())) {
      // The material was the provider's, so the provider is told, once per
      // refused material as the contract asks: a caching provider would
      // otherwise hand it out again until it expires.
      caldavCredentialsResolver.invalidate(server.getId(), server.getAuthProviderName(), exoLogin);
      if (Integer.valueOf(401).equals(outcome.getStatus())) {
        // The one retry the credentials contract allows (EXO-89649): material kept by
        // the provider may have gone stale; one probe more on fresh material, and its
        // answer is the answer.
        outcome = probe(server, account, authorization(server, exoLogin, account, byManagedMode));
        if (CaldavProbeResult.CREDENTIALS.equals(outcome.getResult())) {
          // The fresh material was refused too: told once more.
          caldavCredentialsResolver.invalidate(server.getId(), server.getAuthProviderName(), exoLogin);
        }
      }
    }
    // getResult() carries the classification, getStatus() the raw HTTP code: comparing
    // OK against the latter is never true, and the connection would silently never be
    // recorded while the caller was told it succeeded.
    if (CaldavProbeResult.OK.equals(outcome.getResult())) {
      if (!stillWanted.getAsBoolean()) {
        LOG.debug("CalDAV server {} accepted the account of {}, which is configured meanwhile; nothing is recorded",
                  server.getId(),
                  exoLogin);
        return new CaldavProbeResult(CaldavProbeResult.SUPERSEDED, outcome.getStatus());
      }
      CaldavUserSetting setting = new CaldavUserSetting();
      setting.setUsername(account);
      setting.setServerId(server.getId());
      long identityId = getUserIdentityId(exoLogin);
      CaldavUserSetting previous = replacing ? caldavConnectorStorage.getCaldavSetting(identityId) : null;
      // Agenda's own record of the connection: what "My calendars" reads to show
      // the connector as connected, and what the typed path leaves to the front.
      // Written here so a connection nobody clicked - the login-time attachment
      // of EXO-89653 - shows exactly as a clicked one; the front's own write on
      // the one-click path repeats the same values. Agenda first: it is the
      // write that can still refuse, and it refuses before storing anything,
      // while caldav's can no longer refuse once the account is named. Before the
      // previous account is disconnected too, so a refusal leaves it as it was:
      // agenda keeps it under the previous registration's connector name.
      agendaUserSettingsService.saveUserConnector(server.getProviderName(), account, identityId);
      if (previous != null && StringUtils.isNotBlank(previous.getUsername()) && !caldavServerService.isOnServer(previous, server.getId())) {
        disconnectForUser(identityId, exoLogin);
      }
      caldavConnectorService.createProviderBackedSetting(setting, identityId);
      caldavConnectorStorage.markConnectedByManagedMode(identityId, byManagedMode);
    }
    return outcome;
  }

  /**
   * Whether a connection managed mode made for this user on the designated registration
   * was refused because of their own account, and still would be (EXO-91017): the
   * refusal recorded names this registration, and the provider names the same account
   * for them now - none, when it named none. Another designation, or another account
   * resolved for the user, is worth a new attempt, so the connection is offered again.
   * <p>
   * Never throws: an identity or a record that cannot be read, a registration gone or
   * a provider that cannot answer reads as no refusal, and the connection stays offered.
   *
   * @param exoLogin the eXo login
   * @param serverId the registration managed mode designates for the user
   * @return true when the user's screens offer no connection and say why instead
   */
  public boolean isManagedRefused(String exoLogin, long serverId) {
    try {
      long identityId = getUserIdentityId(exoLogin);
      if (identityId == 0) {
        return false;
      }
      CaldavManagedRefusal refusal = caldavConnectorStorage.getManagedRefusal(identityId);
      if (refusal == null || refusal.serverId() != serverId) {
        return false;
      }
      CaldavServer server = caldavServerService.getServerById(serverId);
      String account = caldavCredentialsResolver.targetAccount(serverId, server.getAuthProviderName(), exoLogin);
      return StringUtils.defaultString(StringUtils.trimToNull(account)).equals(refusal.account());
    } catch (ObjectNotFoundException | RuntimeException e) {
      LOG.debug("The managed CalDAV refusal of {} could not be checked; the connection stays offered", exoLogin, e);
      return false;
    }
  }

  /**
   * Forgets the managed refusals recorded on a registration whose provider an
   * administrator just changed, or whose provider configuration a save just wrote
   * (EXO-91017). The refusal may have been the answer of the authentication now
   * replaced: the users it names are offered the connection again instead of waiting
   * for their next login to retry it.
   *
   * @param serverId the registration whose authentication changed
   */
  public void forgetManagedRefusalsOn(long serverId) {
    int forgotten = caldavConnectorStorage.clearManagedRefusalsOn(serverId);
    if (forgotten > 0) {
      LOG.info("Forgot {} managed CalDAV refusal(s) on server {}: its authentication changed", forgotten, serverId);
    }
  }

  /**
   * Disconnects a user on the platform's initiative - an administrator's change, or
   * the login that finds managed mode no longer governs them. The
   * counterpart of {@link #connectThroughProvider(Long, String, boolean, BooleanSupplier)}: agenda's
   * record of the connection goes as well as caldav's, or "My calendars" would still
   * show a connector whose account is gone. A user's own disconnection goes through
   * the front, which removes agenda's record itself.
   *
   * @param userIdentityId the identity to disconnect
   * @param username the eXo login, null when the identity no longer names anybody
   */
  public void disconnectForUser(long userIdentityId, String username) {
    CaldavUserSetting setting = caldavConnectorStorage.getCaldavSetting(userIdentityId);
    Long serverId = setting.getServerId();
    CaldavServer server = caldavServerService.resolveServer(serverId);
    // A setting naming a row recorded that row's connector - resolveServer falls back
    // to the seed registration when the row is gone, hence the id check. A setting
    // naming none was made through the legacy connector, which agenda recorded under
    // the seed row's provider name: the row resolveServer(null) answers.
    if (server != null && (serverId == null || serverId.longValue() == server.getId())) {
      try {
        agendaUserSettingsService.removeUserConnector(server.getProviderName(), userIdentityId);
      } catch (RuntimeException e) {
        LOG.warn("Agenda's record of the CalDAV connection of user identity {} could not be removed", userIdentityId, e);
      }
    }
    caldavConnectorService.deleteCaldavSetting(userIdentityId, username);
  }

  /**
   * Whether agenda still lists this server's connector as enabled. The registry
   * sets that flag from the server's own {@code active} when it saves the server;
   * agenda's connector settings can change it afterwards on their own.
   *
   * @param providerName the connector name the server is registered under in agenda
   * @return true when agenda knows the connector and has it enabled
   */
  private boolean agendaRemoteProviderEnabled(String providerName) {
    List<RemoteProvider> providers = agendaRemoteEventService.getRemoteProviders();
    return providers != null
           && providers.stream().anyMatch(provider -> StringUtils.equals(provider.getName(), providerName) && provider.isEnabled());
  }

  /**
   * One Depth:0 PROPFIND against a declared server, classified.
   * <p>
   * The authorization is handed in rather than built here: a typed account sends
   * Basic credentials, a provider-backed one sends whatever its provider produced,
   * and everything else about the probe - the request, the timeout, and above all
   * the reading of the answer - must stay identical between the two. Two probes
   * classifying the same answer differently is how one connect path ends up
   * reporting success where the other reports a refusal.
   *
   * @param server the declared registration to probe
   * @param username the account being probed, for the logs
   * @param authorization the Authorization header value to send
   * @return the classified outcome
   */
  private CaldavProbeResult probe(CaldavServer server, String username, String authorization) {
    URI target = URI.create(server.getServerUrl().replace("{username}", username));
    HttpRequest request = HttpRequest.newBuilder(target)
                                     .method("PROPFIND", BodyPublishers.ofString(PROBE_BODY))
                                     .header("Depth", "0")
                                     .header("Content-Type", "application/xml")
                                     .header("Authorization", authorization)
                                     .timeout(Duration.ofSeconds(intProperty(REQUEST_TIMEOUT_PROPERTY,
                                                                             DEFAULT_REQUEST_TIMEOUT)))
                                     .build();
    try {
      HttpResponse<Void> response = transport().send(request, BodyHandlers.discarding());
      int status = response.statusCode();
      if (status == 401 || status == 403) {
        // The person retypes their password; nobody else has anything to do,
        // and the drawer says so in words. Debug, not an incident.
        LOG.debug("CalDAV server {} refused the credentials of account {} ({})", server.getId(), username, status);
        return new CaldavProbeResult(CaldavProbeResult.CREDENTIALS, status);
      }
      if (status == 502 || status == 503 || status == 504) {
        // A gateway in front of the server saying it could not reach it. Told
        // apart from "this is not a CalDAV calendar", which is what every
        // non-207 used to become: the two send the user to different people —
        // one waits or calls their administrator, the other means the declared
        // address is wrong.
        LOG.warn("CalDAV server {} is unreachable: the account {} was refused with {} before reaching it",
                 server.getId(),
                 username,
                 status);
        return new CaldavProbeResult(CaldavProbeResult.CONNECTION, status);
      }
      if (status != 207) {
        LOG.warn("CalDAV server {} did not answer as a CalDAV calendar for account {} ({})",
                 server.getId(),
                 username,
                 status);
        return new CaldavProbeResult(CaldavProbeResult.NOT_CALDAV, status);
      }
      return new CaldavProbeResult(CaldavProbeResult.OK, status);
    } catch (IOException e) {
      // WARN, because an unreachable server is something an administrator must
      // act on and this is the only request a refused connection makes. Without
      // the stack: the probe also runs at every login of every unattached
      // managed user during an outage, and the stack adds nothing to the line.
      // It is logged at DEBUG.
      LOG.warn("CalDAV server {} could not be reached while verifying the account {}: {}", server.getId(), username, e.getMessage());
      LOG.debug("CalDAV server {} unreachable while verifying the account {}", server.getId(), username, e);
      return new CaldavProbeResult(CaldavProbeResult.CONNECTION, null);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      LOG.warn("Interrupted while verifying the account {} against CalDAV server {}", username, server.getId());
      return new CaldavProbeResult(CaldavProbeResult.CONNECTION, null);
    }
  }

  /**
   * The stored CalDAV setting of the user, credentials included — read from
   * the storage on purpose, since the service-level DTO no longer carries
   * the password anywhere.
   *
   * @param username eXo username of the caller
   * @return the stored setting, holding username and decoded password
   * @throws IllegalStateException when no complete credentials are stored
   */
  private CaldavUserSetting getConnectedSetting(String username) {
    CaldavUserSetting setting = caldavConnectorStorage.getCaldavSetting(getUserIdentityId(username));
    // One definition for the whole addon - see CaldavServerService.isConnected.
    if (!caldavServerService.isConnected(setting)) {
      throw new IllegalStateException(NOT_CONNECTED_MESSAGE);
    }
    return setting;
  }

  /**
   * The one registry row a user's relay request may target: the row must
   * exist, be the row the user's account resolves to — otherwise the stored
   * credentials of one server would be injected into requests aimed at
   * another — and be active.
   *
   * @param serverId identifier the request names
   * @param setting the user's stored setting, carrying its server reference
   * @return the authorized registration
   * @throws ObjectNotFoundException when no registration carries the id
   * @throws IllegalAccessException when the row is deactivated or not the
   *           user's connected server
   */
  private CaldavServer resolveAuthorizedServer(long serverId, CaldavUserSetting setting) throws ObjectNotFoundException,
                                                                                         IllegalAccessException {
    CaldavServer requested = caldavServerService.getServerById(serverId);
    CaldavServer effective = caldavServerService.resolveServer(setting.getServerId());
    if (effective == null || effective.getId() != requested.getId()) {
      throw new IllegalAccessException(SERVER_MISMATCH_MESSAGE);
    }
    if (!requested.isActive()) {
      throw new IllegalAccessException(SERVER_INACTIVE_MESSAGE);
    }
    return requested;
  }

  /**
   * The base URI of a declared server, from its registered URL with the
   * {@code {username}} placeholder neutralized — only the scheme and
   * authority are used, since the relay exposes the upstream host's whole
   * path space under the per-server prefix (BlueMind advertises hrefs rooted
   * at {@code /dav/}, wherever its registered URL points).
   *
   * @param server the registration to derive the base from
   * @return the upstream base URI
   */
  private URI serverBaseUri(CaldavServer server) {
    return URI.create(server.getServerUrl().replace("{username}", "u"));
  }

  /**
   * Builds the upstream request: allow-listed headers only, the credentials
   * the configured provider produced — whatever Authorization the browser sent
   * is not in the allow-list, so it is structurally impossible to forward it —
   * and the configured per-request timeout.
   *
   * @param target upstream URI to call
   * @param method allow-listed DAV verb
   * @param headers request headers as the browser sent them, lower-cased
   * @param body request body bytes, possibly empty
   * @param authorization the header value to authenticate with, produced
   *          elsewhere and never assembled here
   * @return the request to send
   */
  private HttpRequest buildUpstreamRequest(URI target,
                                           String method,
                                           Map<String, String> headers,
                                           byte[] body,
                                           String authorization) {
    HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                                             .method(method, BodyPublishers.ofByteArray(body == null ? new byte[0] : body))
                                             .timeout(Duration.ofSeconds(intProperty(REQUEST_TIMEOUT_PROPERTY,
                                                                                     DEFAULT_REQUEST_TIMEOUT)));
    if (headers != null) {
      headers.forEach((name, value) -> {
        if (FORWARDED_REQUEST_HEADERS.contains(StringUtils.lowerCase(name, Locale.ENGLISH)) && StringUtils.isNotBlank(value)) {
          builder.header(name, value);
        }
      });
    }
    builder.header("Authorization", authorization);
    builder.header("User-Agent", "eXo-CalDAV-Relay");
    return builder.build();
  }

  /**
   * The credentials the forwarded request travels with, as the server row's
   * configured provider produced them for this user.
   * <p>
   * A production failure surfaces as {@link IllegalStateException} carrying
   * {@value #NOT_CONNECTED_MESSAGE}, the same answer the drawer already knows
   * how to read: from the browser's side, credentials that cannot be produced
   * and credentials that were never stored are one situation — this account
   * cannot talk to its server, reconnect it.
   *
   * @param server the registration the request is authorized against
   * @param username eXo login of the caller
   * @return the Authorization header value
   * @throws IllegalStateException when the provider produces nothing
   */
  private String authorization(CaldavServer server, String username) {
    try {
      return caldavCredentialsResolver.authorization(server.getId(), server.getAuthProviderName(), username);
    } catch (CalDavException e) {
      throw new IllegalStateException(NOT_CONNECTED_MESSAGE, e);
    }
  }

  /**
   * The authorization of a one-click connect. When the provider says the remote
   * authority refused the account it named for the user, and managed mode makes the
   * connection, the refusal is recorded before the failure propagates.
   *
   * @param server the registration connected to
   * @param username the eXo login connecting
   * @param account the account the provider named
   * @param byManagedMode whether managed mode makes the connection
   * @return the header value to send
   * @throws IllegalStateException when the provider produced no credentials
   */
  private String authorization(CaldavServer server, String username, String account, boolean byManagedMode) {
    try {
      return authorization(server, username);
    } catch (IllegalStateException e) {
      if (byManagedMode && ExceptionUtils.indexOfType(e, ConnectorTargetRefusedException.class) >= 0) {
        recordManagedRefusal(username, server.getId(), account);
      }
      throw e;
    }
  }

  /**
   * Records a refused managed connection against the user's identity; a login that
   * names no identity records nothing.
   *
   * @param exoLogin the eXo login
   * @param serverId the designated registration
   * @param account the account the provider named, blank when none
   */
  private void recordManagedRefusal(String exoLogin, long serverId, String account) {
    long identityId = getUserIdentityId(exoLogin);
    if (identityId != 0) {
      caldavConnectorStorage.saveManagedRefusal(identityId,
                                                new CaldavManagedRefusal(serverId,
                                                                         StringUtils.defaultString(StringUtils.trimToNull(account))));
    }
  }

  /**
   * Sends the upstream request and shapes the answer for the browser:
   * bounded body read, response-header allow-list, href rewriting for DAV
   * XML bodies and Location-family headers, and the credential-status
   * translation. Transport failures come back as a 502 carrying
   * {@code caldav.error.connection} — the honest "the platform could not
   * reach the CalDAV server", distinct from any eXo failure.
   *
   * @param request the upstream request to send
   * @param upstreamBase the upstream base URI, for absolute-href matching
   * @param relayPrefix the relay prefix hrefs are rewritten onto
   * @param server the registration whose provider is told of a refusal
   * @param username the eXo user the request is relayed for
   * @param retryOnFreshMaterial builds the same request on freshly produced material,
   *          after telling the provider the first was refused; asked once, and only
   *          on a 401; null when the provider's material cannot be refreshed
   * @return the response to hand the browser
   */
  private CaldavRelayedResponse execute(HttpRequest request,
                                        URI upstreamBase,
                                        String relayPrefix,
                                        CaldavServer server,
                                        String username,
                                        java.util.function.Supplier<HttpRequest> retryOnFreshMaterial) {
    try {
      HttpResponse<InputStream> response = transport().send(request, BodyHandlers.ofInputStream());
      if (response.statusCode() == 401 && retryOnFreshMaterial != null) {
        response.body().close();
        LOG.debug("CalDAV server refused the provider's material for {}; retrying once with fresh material", request.uri());
        response = transport().send(retryOnFreshMaterial.get(), BodyHandlers.ofInputStream());
      }
      byte[] body = readBounded(response.body());
      if (body == null) {
        LOG.warn("CalDAV relay response from server exceeded the configured cap of {} bytes", getMaxBodyBytes());
        return refusal(502, RESPONSE_TOO_LARGE_MESSAGE);
      }
      int status = response.statusCode();
      if (status == 401 || status == 407) {
        // The provider's material was refused: told once, so a caching provider
        // forgets it (Personal has nothing to forget).
        caldavCredentialsResolver.invalidate(server.getId(), server.getAuthProviderName(), username);
        // The STORED CalDAV credentials are refused: never let this travel
        // as a 401, which the platform and the browser both read as "the eXo
        // user is unauthenticated" (and, with WWW-Authenticate, as an
        // invitation to pop the browser's own Basic dialog).
        return refusal(403, "caldav.error.credentials");
      }
      Map<String, String> headers = new LinkedHashMap<>();
      response.headers().map().forEach((name, values) -> {
        String lower = StringUtils.lowerCase(name, Locale.ENGLISH);
        if (!values.isEmpty()) {
          if (FORWARDED_RESPONSE_HEADERS.contains(lower)) {
            headers.put(lower, values.get(0));
          } else if (REWRITTEN_RESPONSE_HEADERS.contains(lower)) {
            headers.put(lower, rewriteHrefValue(values.get(0), upstreamBase, relayPrefix));
          }
        }
      });
      String contentType = headers.get(CONTENT_TYPE_HEADER);
      if (contentType != null && contentType.toLowerCase(Locale.ENGLISH).contains("xml") && body.length > 0) {
        Charset charset = charsetOf(contentType);
        body = rewriteHrefs(new String(body, charset), upstreamBase, relayPrefix).getBytes(charset);
      }
      return new CaldavRelayedResponse(status, headers, body);
    } catch (IOException e) {
      LOG.debug("CalDAV relay could not reach the upstream server", e);
      return refusal(502, "caldav.error.connection");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return refusal(502, "caldav.error.connection");
    }
  }

  /**
   * A response produced by the relay itself, marked as such: the
   * {@value #RELAY_CODE_HEADER} header is what lets the browser tell a relay
   * verdict from the same status genuinely answered by the upstream server.
   *
   * @param status HTTP status to answer
   * @param code machine-readable relay code
   * @return the relay's own response
   */
  private CaldavRelayedResponse refusal(int status, String code) {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put(RELAY_CODE_HEADER, code);
    return new CaldavRelayedResponse(status, headers, new byte[0]);
  }

  /**
   * Reads a response body up to the configured cap.
   *
   * @param stream the upstream body stream
   * @return the bytes, or null when the body exceeds the cap
   * @throws IOException when the read itself fails
   */
  private byte[] readBounded(InputStream stream) throws IOException {
    long max = getMaxBodyBytes();
    try (InputStream body = stream) {
      byte[] bytes = body.readNBytes((int) Math.min(max + 1, Integer.MAX_VALUE));
      return bytes.length > max ? null : bytes;
    }
  }

  /**
   * Rewrites every DAV href of a multistatus body into relay space, so that
   * the URL space the browser sees is closed under the relay: any href a
   * response advertises — BlueMind's {@code /dav/}-rooted ones included —
   * resolves back under {@code /caldav/rest/dav/{serverId}/} instead of
   * escaping to the platform root, which is the exact bug class that
   * produced "cannot find homeUrl" against BlueMind when hrefs resolved
   * against the wrong base.
   *
   * @param xml the multistatus body
   * @param upstreamBase the upstream base URI, for absolute-href matching
   * @param relayPrefix the relay prefix to root hrefs at
   * @return the body with every rewritable href moved into relay space
   */
  protected String rewriteHrefs(String xml, URI upstreamBase, String relayPrefix) {
    Matcher matcher = HREF_PATTERN.matcher(xml);
    StringBuilder rewritten = new StringBuilder();
    while (matcher.find()) {
      String value = rewriteHrefValue(matcher.group(2), upstreamBase, relayPrefix);
      matcher.appendReplacement(rewritten,
                                Matcher.quoteReplacement(matcher.group(1) + value + matcher.group(3)));
    }
    matcher.appendTail(rewritten);
    return rewritten.toString();
  }

  /**
   * Rewrites one href value into relay space: a path-rooted href is prefixed,
   * an absolute URL naming the upstream host is folded onto the prefix, and
   * anything else — notably an absolute URL naming a foreign host — is left
   * untouched, because rewriting it would turn the relay into an open proxy
   * toward hosts no administrator declared.
   *
   * @param value the href text, possibly percent-encoded
   * @param upstreamBase the upstream base URI
   * @param relayPrefix the relay prefix to root the href at
   * @return the rewritten href, or the value unchanged
   */
  protected String rewriteHrefValue(String value, URI upstreamBase, String relayPrefix) {
    String trimmed = StringUtils.trimToEmpty(value);
    if (trimmed.startsWith("/")) {
      return relayPrefix + trimmed;
    }
    try {
      URI uri = URI.create(trimmed);
      if (uri.isAbsolute() && sameAuthority(uri, upstreamBase)) {
        String path = StringUtils.defaultIfBlank(uri.getRawPath(), "/");
        return relayPrefix + path + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
      }
    } catch (IllegalArgumentException e) {
      LOG.debug("Unparseable href left unrewritten by the CalDAV relay", e);
    }
    return value;
  }

  /**
   * Whether two URIs name the same server: same scheme, same host ignoring
   * case, same effective port — the default of the scheme when none is
   * written.
   *
   * @param first one URI
   * @param second the other URI
   * @return true when both name the same authority
   */
  private boolean sameAuthority(URI first, URI second) {
    return StringUtils.equalsIgnoreCase(first.getScheme(), second.getScheme())
        && StringUtils.equalsIgnoreCase(first.getHost(), second.getHost())
        && effectivePort(first) == effectivePort(second);
  }

  /**
   * The port a URI actually addresses: the written one, else the scheme's
   * default.
   *
   * @param uri the URI to read
   * @return the effective port
   */
  private int effectivePort(URI uri) {
    if (uri.getPort() != -1) {
      return uri.getPort();
    }
    return StringUtils.equalsIgnoreCase(uri.getScheme(), "https") ? 443 : 80;
  }

  /**
   * The charset a Content-Type declares, else UTF-8 — what every DAV server
   * in practice emits.
   *
   * @param contentType the Content-Type header value
   * @return the charset to decode and re-encode the body with
   */
  private Charset charsetOf(String contentType) {
    Matcher matcher = Pattern.compile("charset=\"?([A-Za-z0-9._\\-]+)\"?", Pattern.CASE_INSENSITIVE).matcher(contentType);
    if (matcher.find()) {
      try {
        return Charset.forName(matcher.group(1));
      } catch (IllegalArgumentException e) {
        LOG.debug("Unknown charset '{}' in a relayed CalDAV response, using UTF-8", matcher.group(1));
      }
    }
    return StandardCharsets.UTF_8;
  }

  /**
   * The Basic Authorization header value for a credential pair.
   *
   * @param username account username
   * @param password account password
   * @return the header value
   */
  private String basicAuth(String username, String password) {
    return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
  }

  /**
   * The social identity id of an eXo user, which is how the per-user settings
   * are keyed.
   *
   * @param username eXo username
   * @return the identity id, or 0 when the identity cannot be resolved
   */
  private long getUserIdentityId(String username) {
    Identity identity = identityManager.getOrCreateIdentity(OrganizationIdentityProvider.NAME, username);
    return identity == null ? 0 : Long.parseLong(identity.getId());
  }

  /**
   * An integer deployment property, else its default.
   *
   * @param name property name
   * @param defaultValue value when unset or unreadable
   * @return the configured value
   */
  private static int intProperty(String name, int defaultValue) {
    try {
      return Integer.parseInt(System.getProperty(name, String.valueOf(defaultValue)));
    } catch (NumberFormatException e) {
      return defaultValue;
    }
  }

  /**
   * A long deployment property, else its default.
   *
   * @param name property name
   * @param defaultValue value when unset or unreadable
   * @return the configured value
   */
  private static long longProperty(String name, long defaultValue) {
    try {
      return Long.parseLong(System.getProperty(name, String.valueOf(defaultValue)));
    } catch (NumberFormatException e) {
      return defaultValue;
    }
  }
}
