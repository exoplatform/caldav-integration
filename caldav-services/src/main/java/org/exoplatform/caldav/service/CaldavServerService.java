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

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.util.ClassUtils;

import org.exoplatform.agenda.model.RemoteProvider;
import org.exoplatform.agenda.service.AgendaRemoteEventService;
import org.exoplatform.caldav.model.CaldavUserSetting;
import org.exoplatform.caldav.client.CalDavException;
import org.exoplatform.caldav.model.CaldavServer;
import org.exoplatform.caldav.model.CaldavServerProviderConfig;
import org.exoplatform.caldav.model.ForeignWriter;
import org.exoplatform.caldav.model.MirrorTargetKind;
import org.exoplatform.caldav.model.WriteChannel;
import org.exoplatform.caldav.model.ServerQuirk;
import org.exoplatform.caldav.model.ServerQuirkDirection;
import org.exoplatform.caldav.model.ServerQuirkEffect;
import org.exoplatform.caldav.plugin.CalendarServerSeed;
import org.exoplatform.caldav.provider.CaldavCredentialsResolver;
import org.exoplatform.caldav.storage.CaldavServerStorage;
import org.exoplatform.caldav.utils.CaldavConnectorUtils;
import org.exoplatform.caldav.utils.CopySettingsFingerprint;
import org.exoplatform.caldav.event.CaldavServerAuthenticationChangedEvent;
import org.exoplatform.caldav.event.CaldavServerProviderChangedEvent;
import org.exoplatform.commons.api.settings.SettingService;
import org.exoplatform.commons.api.settings.SettingValue;
import org.exoplatform.commons.api.settings.data.Context;
import org.exoplatform.commons.api.settings.data.Scope;
import org.exoplatform.commons.exception.ObjectNotFoundException;
import org.exoplatform.commons.file.model.FileItem;
import org.exoplatform.commons.file.services.FileService;
import org.exoplatform.container.ExoContainerContext;
import org.exoplatform.container.PortalContainer;
import org.exoplatform.container.RootContainer.PortalContainerPostCreateTask;
import org.exoplatform.container.component.RequestLifeCycle;
import org.exoplatform.portal.config.UserACL;
import org.exoplatform.services.connector.credentials.ConnectorCredentialsContext;
import org.exoplatform.services.connector.credentials.ConnectorCredentialsException;
import org.exoplatform.services.connector.credentials.ConnectorProviderConfigStorage;
import org.exoplatform.services.log.ExoLogger;
import org.exoplatform.services.log.Log;
import org.exoplatform.services.security.Identity;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.ServletContext;
import lombok.SneakyThrows;

/**
 * The registry of CalDAV servers a deployment offers its users: what an
 * administrator declares in the third section of the agenda administration
 * page. Holds all the business logic — who may write (platform
 * administrators), the provider naming that bridges each registration to an
 * agenda remote provider with zero agenda backend change, the seeding that
 * migrates the legacy configuration property, and the URL resolution the
 * per-user connector settings read.
 */
@Service
public class CaldavServerService {

  /**
   * Provider name of the seed registration — the name the kernel plugin has
   * always registered on the agenda side — and the prefix every derived
   * provider name starts with.
   */
  public static final String       CALDAV_PROVIDER_NAME          = "agenda.caldavCalendar";

  /**
   * Legacy configuration property holding the single CalDAV server URL.
   * Becomes the seed row, then stays forever as a deprecated fallback for
   * deployments whose registry is empty. Never dropped.
   */
  public static final String       CALDAV_SERVER_URL_PROPERTY    = "exo.agenda.caldav.connector.url";

  /**
   * Legacy configuration property telling whether the single CalDAV connector
   * is enabled; read once, to give the seed row its initial activation.
   */
  public static final String       CALDAV_ENABLED_PROPERTY       = "exo.agenda.caldav.connector.enabled";

  /** The name the Stalwart seed is declared under. */
  public static final String       STALWART_SERVER_NAME          = "Stalwart";

  /**
   * Address the Stalwart seed row falls back to when the deployment named none
   * through {@link #CALDAV_SERVER_URL_PROPERTY}.
   *
   * <p>
   * <b>It is a placeholder, and it is one on purpose (EXO-89794).</b> This
   * constant used to read {@code http://localhost:8888/dav/cal/{username}/} —
   * the local development rig — so a fresh install shipped an <i>active</i>
   * registration pointing at its own loopback interface, through which a
   * connected user could drive the relay's verbs at a row nobody had typed.
   * A product default must not name a host that exists only on a developer's
   * machine, and it must certainly not arrive switched on.
   *
   * <p>
   * The replacement is an RFC 2606 {@code .invalid} name, which is guaranteed
   * never to resolve: it cannot be a live target under any deployment's
   * resolver, it reads unmistakably as "replace me", and it fails the address
   * check — which is what makes the row arrive inactive, see
   * {@link #seedDefaultServers()}. The rig keeps working the documented way,
   * by setting {@link #CALDAV_SERVER_URL_PROPERTY} (plus the opt-ins the
   * address check reads); it no longer works by being the shipped default.
   */
  public static final String       DEFAULT_STALWART_URL          = "https://stalwart.example.invalid/dav/cal/{username}/";

  private static final String      SERVER_MANDATORY_MESSAGE      = "caldav.server.mandatory";

  private static final String      SERVER_NAME_MANDATORY_MESSAGE = "caldav.server.nameMandatory";

  private static final String      SERVER_URL_MANDATORY_MESSAGE  = "caldav.server.urlMandatory";

  /** A save that moves a registration to a credentials provider nothing registers. */
  static final String              AUTH_PROVIDER_UNKNOWN_MESSAGE = "caldav.server.authProviderUnknown";

  /**
   * The refusal of a write channel the server behind the registration cannot
   * speak (EXO-90307): {@code BLUEMIND_IMPORT} calls BlueMind's own REST
   * endpoints and is offered to a BlueMind registration only.
   */
  public static final String       WRITE_CHANNEL_NOT_SUPPORTED_MESSAGE = "caldav.server.writeChannelUnavailable";

  /**
   * The refusal of a write channel an installed add-on offers, on a
   * registration that add-on does not recognise as one of its servers, as the
   * save would leave it: the channel exists, so the refusal does not send the
   * administrator to standard CalDAV, which would bring back the duplicates
   * the channel avoids. The add-on alone knows what makes a registration its
   * own (BlueMind's: its name), so the sentence names no rule.
   */
  public static final String       WRITE_CHANNEL_NOT_RECOGNISED_MESSAGE = "caldav.server.writeChannelNotRecognised";

  private static final Log         LOG                           = ExoLogger.getLogger(CaldavServerService.class);

  @Autowired
  private CaldavServerStorage      caldavServerStorage;

  @Autowired
  private ApplicationEventPublisher eventPublisher;

  @Autowired
  private CaldavServerQuirkService caldavServerQuirkService;

  @Autowired
  private CaldavServerUrlValidator caldavServerUrlValidator;

  /**
   * The instance-wide server choice, injected one way only. Managed mode reads
   * this registry's storage rather than this service, precisely so that this
   * service may ask it whether a row is the managed one before taking that row
   * out of service — the reverse edge would close a bean cycle.
   */
  @Autowired
  private CaldavManagedModeService caldavManagedModeService;

  @Autowired
  private UserACL                  userAcl;

  @Autowired
  private AgendaRemoteEventService agendaRemoteEventService;

  // required = false, the same reason CaldavRelayService guards its own resolver: the
  // storage is a bean of another WAR, so it is undefined in this addon's Spring test
  // contexts.
  @Autowired(required = false)
  private ConnectorProviderConfigStorage providerConfigStorage;

  // required = false for the same reason: the resolver needs the credentials service of
  // another WAR.
  @Autowired(required = false)
  private CaldavCredentialsResolver      caldavCredentialsResolver;

  /**
   * The server flavours installed (EXO-90730): which product a registration
   * stands for, the write channels it may declare, and the sessions it keeps
   * per account (EXO-90397). A session is opened under a registration's
   * address and provider, so a registration that is edited or deleted
   * invalidates every one of them on this node; on another node a kept
   * session lives until its lifetime runs out. Optional so that a context
   * without it reads every registration as plain CalDAV.
   */
  @Autowired(required = false)
  private CalendarServerFlavourRegistry calendarServerFlavourRegistry;

  /**
   * The rows calendar server products contribute to a first install
   * (EXO-90737), beside the host's own default. Optional so that a context
   * without it seeds the default only.
   */
  @Autowired(required = false)
  private CalendarServerSeedRegistry calendarServerSeedRegistry;

  @Autowired
  private SettingService           settingService;

  @Autowired
  private FileService              fileService;

  @Autowired
  private PortalContainer         portalContainer;

  /**
   * How long a deployment stays on a server's list after the last time a copy
   * of its was read there.
   *
   * <p>
   * A month, the same window {@code quirkRetentionDays} holds a behaviour for,
   * and for the same reason: the entry answers "is another deployment writing
   * here", and one nothing has seen for a month is not a thing to act on today.
   * It is also what lets the section empty itself — an administrator who moved
   * one of the two deployments to its own account, and removed the copies the
   * other left behind, gets their drawer back without having to clear anything.
   * Long enough that a quiet fortnight does not erase a live finding: the
   * sweep reads every account every few minutes, so a condition that still
   * holds is re-seen the same day.
   */
  @Value("${exo.agenda.caldav.mirror.foreignWriterRetentionDays:30}")
  private long                        foreignWriterRetentionDays;

  /**
   * Hands the seeding of the registry to the portal container's post-create
   * phase — the same deferral agenda's own provider plugin uses — because a
   * seeded row needs its agenda remote provider written, and agenda's kernel
   * services are only safely callable once the portal container is up.
   *
   * <p>
   * <b>When that is, exactly.</b> This bean is created while the bridge
   * finishes the Spring contexts one by one in ascending priority, and by then
   * the portal container reports itself started, so the kernel runs a
   * post-create task registered now <em>immediately</em>, on this thread:
   * seeding happens while this web application's context finishes, before
   * the contexts of higher priority — the BlueMind add-on's among them — have
   * created their singletons. A contributed seed is found anyway: the bridge
   * registered every exported bean into this context before any context
   * finished, and reading the contribution creates it in its own context on
   * demand ({@link CalendarServerSeedRegistry}).
   */
  @PostConstruct
  public void start() {
    PortalContainer.addInitTask(portalContainer.getPortalContext(), new PortalContainerPostCreateTask() {
      /**
       * Runs the seeding inside a container request lifecycle, logging
       * instead of failing the boot.
       *
       * @param context servlet context the task runs for
       * @param container the created portal container
       */
      public void execute(ServletContext context, PortalContainer container) {
        ExoContainerContext.setCurrentContainer(container);
        RequestLifeCycle.begin(container);
        try {
          seedDefaultServers();
        } catch (Exception e) {
          LOG.warn("Error seeding the default CalDAV servers", e);
        } finally {
          RequestLifeCycle.end();
        }
      }
    });
  }

  /**
   * Seeds an EMPTY registry — never over an administrator's rows — with the
   * host's own default and every contributed seed:
   * <ul>
   * <li><b>Stalwart</b>, the host's default, under the fixed legacy provider
   * name so accounts connected before the registry existed keep resolving;
   * its URL comes from the legacy property when set, else the literal
   * default, and its activation from the legacy enabled property
   * (historically enabled).</li>
   * <li><b>Every contributed seed</b> (EXO-90737), in the order
   * {@link CalendarServerSeedRegistry#effectiveSeeds()} gives them — one per
   * product — as a normally-named row whose agenda remote provider is
   * upserted here, since no kernel plugin declares it. The seed says what the
   * row carries: its name, address, excusals, destination calendar and write
   * channel; the host alone decides its activation and its provider. A seed
   * whose name is already taken by a row seeded in this pass is left out, so
   * a pass never writes two rows of one name. A fresh install receives a
   * BlueMind row only from such a seed, the BlueMind add-on's.
   * <p>
   * {@code answerLinksInCopy} is stated rather than defaulted — the model is
   * built positionally through its all-arguments constructor, so the field
   * initialiser is overwritten whatever the seed passes, and the seed passes
   * {@code true}. It happens to be the model's own default and the presets'
   * value too, so they agree; it is simply stated twice rather than
   * once.</li>
   * </ul>
   *
   * <p>
   * <b>A seeded row is switched ON only when its address passes the same check
   * an administrator's would (EXO-89794).</b> Seeding used to be exempt from
   * the address check of EXO-89774 altogether, which left the loophole that
   * check was written to close: a fresh install carried an <i>active</i>
   * registration at {@code http://localhost:8888/dav/cal/{username}/}, so a
   * connected user could drive the relay's allowed verbs at loopback through a
   * row nobody had typed. Neither the check nor the seeds are the thing to
   * drop; what had to go is the row arriving <i>switched on</i> without ever
   * meeting the check.
   *
   * <p>
   * So the seeds are still written — they are the pre-filled form an
   * administrator edits, and skipping them would leave a fresh install with an
   * empty administration screen and no hint of what belongs in it — but their
   * activation is the address check's answer, not a constant:
   * <ul>
   * <li>An address the deployment actually named and vouched for — through
   * {@link #CALDAV_SERVER_URL_PROPERTY}, plus whichever of the four
   * {@code exo.agenda.caldav.server.*} opt-ins that address needs — passes,
   * and the row is seeded active exactly as before. This is how the local
   * development rig keeps working: through its documented properties, not
   * through a default that walks past them.</li>
   * <li>Anything else — both shipped placeholders included — is seeded
   * <b>inactive</b>, and said out loud in the log (see
   * {@link #isDeclarableSeedAddress(String, String)}). Inactive is the honest
   * state for an address nobody has vouched for: no user is offered the
   * connector, nothing can be driven at it, and switching it on later is a
   * write that {@link #setServerActive(long, boolean, String)} already puts
   * through the full check. The administrator edits the row, which is checked
   * too, and turns it on — the check is never bypassed, only deferred to the
   * person who knows the address.</li>
   * </ul>
   *
   * <p>
   * This governs a <b>fresh</b> registry and nothing else. The guard below is
   * the whole upgrade story: a deployment that already holds rows returns
   * before any of this runs, so an install that has been serving its users for
   * months does not find its servers deactivated — or judged at all — by
   * taking this version — nor finds a row added because a contribution was
   * installed after its first boot. That pass is logged, naming the seeds it
   * did not write.
   */
  protected void seedDefaultServers() {
    long existing = caldavServerStorage.countServers();
    if (existing > 0) {
      LOG.info("The CalDAV server registry already holds {} registration(s): nothing is seeded, contributed seeds {} included",
               existing,
               contributedSeeds().stream()
                                 .map(seed -> seed.id() + " (" + ClassUtils.getUserClass(seed).getName() + ")")
                                 .toList());
      return;
    }
    String stalwartUrl = System.getProperty(CALDAV_SERVER_URL_PROPERTY);
    if (StringUtils.isBlank(stalwartUrl)) {
      stalwartUrl = DEFAULT_STALWART_URL;
    }
    // The address check runs FIRST, and unconditionally: a deployment holding
    // an unvalidatable registration has to say so at boot whatever the legacy
    // enabled property says. Ordering the operands the other way round would
    // let `enabled=false` short-circuit the warning away, and the row would be
    // off for a reason nobody could read.
    boolean stalwartActive = isDeclarableSeedAddress(STALWART_SERVER_NAME, stalwartUrl)
        && !StringUtils.equalsIgnoreCase(System.getProperty(CALDAV_ENABLED_PROPERTY), "false");
    caldavServerStorage.createSeedServer(new CaldavServer(0, null, STALWART_SERVER_NAME, null, stalwartUrl, stalwartActive, null, null,
                                                          null, null, true, null, null, null, null, null,
                                                          MirrorTargetKind.DEDICATED_CALENDAR, null, null, WriteChannel.CALDAV),
                                         CALDAV_PROVIDER_NAME);
    // The kernel plugin only CREATES the provider when missing — an existing
    // one keeps whatever enabled state it holds (an admin may have disabled
    // it, or a deleted seed left it off). The row being seeded is the truth
    // now, so its activation is pushed onto the provider explicitly; on a
    // fresh install both writes carry the same property-driven value.
    saveAgendaRemoteProvider(new CaldavServer(0, CALDAV_PROVIDER_NAME, STALWART_SERVER_NAME, null, stalwartUrl, stalwartActive, null,
                                              null, null, null, true, null, null, null, null, null,
                                              MirrorTargetKind.DEDICATED_CALENDAR, null, null, WriteChannel.CALDAV));
    LOG.info("Seeded the Stalwart CalDAV server ({}), active: {}", stalwartUrl, stalwartActive);
    Set<String> seededNames = new HashSet<>();
    seededNames.add(STALWART_SERVER_NAME.toLowerCase(Locale.ROOT));
    for (CalendarServerSeed seed : contributedSeeds()) {
      if (!seededNames.add(seed.name().toLowerCase(Locale.ROOT))) {
        LOG.warn("CalDAV server seed '{}' of {} is left out: a row named '{}' is already seeded",
                 seed.id(),
                 ClassUtils.getUserClass(seed).getName(),
                 seed.name());
        continue;
      }
      try {
        seedContributedServer(seed);
      } catch (RuntimeException e) {
        LOG.warn("CalDAV server seed '{}' of {} could not be seeded", seed.id(), ClassUtils.getUserClass(seed).getName(), e);
      }
    }
  }

  /**
   * The contributed seeds a fresh registry receives, none when no seed
   * registry is installed.
   *
   * @return the effective seeds, in order, never null
   */
  private List<CalendarServerSeed> contributedSeeds() {
    return calendarServerSeedRegistry == null ? List.of() : calendarServerSeedRegistry.effectiveSeeds();
  }

  /**
   * Writes one contributed seed's row and its agenda remote provider,
   * activated only when its address passes the check an administrator's would.
   *
   * @param seed the contribution, one that describes itself
   */
  private void seedContributedServer(CalendarServerSeed seed) {
    String name = seed.name();
    String serverUrl = seed.serverUrl();
    List<ServerQuirk> quirks = Objects.requireNonNullElse(seed.quirks(), List.of());
    quirks.stream()
          .filter(quirk -> quirk != null && quirk.getEffect() != ServerQuirkEffect.TOLERATE)
          .forEach(quirk -> LOG.warn("CalDAV server seed '{}' names {}, which changes what eXo writes: a seed writes tolerance"
              + " entries only, so it is left out", seed.id(), quirk.name()));
    MirrorTargetKind mirrorTarget = Objects.requireNonNullElse(seed.mirrorTarget(), MirrorTargetKind.DEDICATED_CALENDAR);
    WriteChannel writeChannel = Objects.requireNonNullElse(seed.writeChannel(), WriteChannel.CALDAV);
    boolean active = isDeclarableSeedAddress(name, serverUrl);
    CaldavServer created = caldavServerStorage.createServer(new CaldavServer(0, null, name, null, serverUrl,
                                                                             active, null, null, null, null, true,
                                                                             seedExcusals(quirks, ServerQuirkDirection.ADDED),
                                                                             seedExcusals(quirks, ServerQuirkDirection.DROPPED),
                                                                             null, null, null,
                                                                             mirrorTarget, null, null, writeChannel),
                                                            CALDAV_PROVIDER_NAME);
    saveAgendaRemoteProvider(created);
    LOG.info("Seeded the {} CalDAV server ({}), active: {}, contributed by {}",
             name,
             serverUrl,
             active,
             ClassUtils.getUserClass(seed).getName());
  }

  /**
   * The stored list one of a seeded row's tolerance columns receives: the
   * patterns of every entry of the seed's {@link CalendarServerSeed#quirks()}
   * pointing in one direction, joined the way a tick in the drawer joins them.
   *
   * <p>
   * Which column an entry belongs in is the entry's own declaration, read the
   * way {@code CaldavServerQuirkService} reads it: an entry that changes what
   * eXo writes ({@link ServerQuirkEffect#OMIT}) belongs in neither tolerance
   * list, an added property in the ignored list, a dropped or rewritten one
   * in the dropped list. Deciding it here from the direction rather than
   * spelling the two lists out is what keeps a seed entry from ever being
   * filed under the wrong column.
   *
   * <p>
   * <b>"Neither tolerance list" means written nowhere.</b> The seed asks for
   * the two tolerance columns and passes {@code null} for
   * {@code omittedProperties}, so an {@code OMIT} entry is dropped by the
   * filter above with nothing routing it to a third column. It is not dropped
   * silently: {@link #seedContributedServer(CalendarServerSeed)} warns about
   * it at boot, and for the BlueMind seed
   * {@code CaldavServerServiceTest#shouldSeedNoEntryThatWouldBeWrittenNowhere}
   * fails the moment such an entry is named. The browser path does not behave
   * this way — {@code serverPresets.js} walks {@code QUIRKS[quirkId].list} and
   * {@code omitsSoloOrganizer} maps to the omitted list, so a preset naming it
   * writes it.
   *
   * <p>
   * The separator is the comma {@link ServerQuirk#listMatches(String, String)}
   * splits on and {@code serverQuirks.js} joins with, so the row reads back
   * exactly as one an administrator ticked.
   *
   * @param quirks the seed's catalogue entries
   * @param column which of the two tolerance columns is being filled, named by
   *          the direction that files an entry into it — {@code ADDED} for the
   *          ignored list, {@code DROPPED} for the dropped one. Only those two
   *          are columns; {@code REWRITTEN} names no column of its own, which
   *          is what {@link #toleranceColumn(ServerQuirkDirection)} says.
   * @return the comma-joined patterns, empty when no seed entry belongs in
   *         that column — never null, since null means "this server has never
   *         been asked" and falls back to the deployment-wide property, while
   *         an empty string is this row's own "excuse nothing here" and blocks
   *         that fallback. Both readers agree on it:
   *         {@code ServerExcusals.of} keeps a non-null server value whatever
   *         it holds and {@code ServerQuirk.listMatches} matches nothing in a
   *         blank one, and {@code CaldavServerQuirkService.effective} takes
   *         the same branch. <b>Stated with one limit</b>: that contract lives
   *         in the Java readers, not in the column. An RDBMS that folds an
   *         empty string into NULL on write — Oracle does exactly that for
   *         {@code VARCHAR2}/{@code NVARCHAR2} — would read the row back as
   *         "never asked" and silently restore the global fallback. Untested
   *         here, and moot for this seed, whose two columns both carry
   *         patterns; it bites the row an administrator empties by unticking
   *         the last box, and the {@code ''} {@code serverPresets.js} writes
   *         for Stalwart. Worth one round-trip check on Oracle before the
   *         empty string is relied on as an answer.
   */
  private static String seedExcusals(List<ServerQuirk> quirks, ServerQuirkDirection column) {
    return quirks.stream()
                 .filter(Objects::nonNull)
                 .filter(quirk -> quirk.getEffect() == ServerQuirkEffect.TOLERATE)
                 .filter(quirk -> toleranceColumn(quirk.getDirection()) == column)
                 .flatMap(quirk -> quirk.getPatterns().stream())
                 .collect(Collectors.joining(","));
  }

  /**
   * Which tolerance column an entry's direction files it under, written as the
   * same switch {@code CaldavServerQuirkService.listFor} uses, so the two
   * cannot drift.
   *
   * <p>
   * There are three directions and two columns, and spelling the collapse out
   * is the point: {@code REWRITTEN} shares the dropped list with
   * {@code DROPPED} — the invitation text BlueMind rewrites is excused by the
   * same column as the conference link it drops. Testing
   * {@code direction == ADDED} would compute the same answer while reading as
   * though a {@code REWRITTEN} column existed somewhere.
   *
   * @param direction the direction an entry declares
   * @return {@code ADDED} for the ignored column, {@code DROPPED} for the
   *         dropped one — never {@code REWRITTEN}
   */
  private static ServerQuirkDirection toleranceColumn(ServerQuirkDirection direction) {
    return switch (direction) {
      case ADDED -> ServerQuirkDirection.ADDED;
      case DROPPED, REWRITTEN -> ServerQuirkDirection.DROPPED;
    };
  }

  /**
   * Whether a row about to be seeded may arrive switched on: it may exactly
   * when its address passes the check an administrator's would (EXO-89774) —
   * and when it does not, says so at boot, naming the address, the reason and
   * the properties that would settle it.
   *
   * <p>
   * One method rather than two deliberately. The activation and the warning
   * are the same judgement, and when they were separate — a gate that did not
   * exist, and a warning that only described the gap — the seed could ship
   * active while the log said the address would be refused. Reading the answer
   * once, here, is what keeps the two from ever disagreeing again.
   *
   * <p>
   * The warning survives the gate rather than being replaced by it, and that
   * matters: a deployment now holds a registration it cannot use, and the
   * administrator has to be able to find out why from the boot log rather than
   * from a connector that silently never appears. The check is not the
   * administration screen's to explain — the row is inactive before anyone
   * opens it.
   *
   * @param name display name of the row being seeded, for the log line
   * @param url address the row is being seeded with
   * @return true when the address passes and the row may be seeded active
   */
  private boolean isDeclarableSeedAddress(String name, String url) {
    try {
      caldavServerUrlValidator.validate(url);
      return true;
    } catch (IllegalArgumentException e) {
      LOG.warn("The seeded CalDAV server {} carries the address {}, which the platform must not be made to connect to ({}), "
          + "so the row is seeded INACTIVE: no user is offered it and nothing is driven at it. Replace the address from the "
          + "administration screen and switch the row on, or — if that address is the one this deployment means — opt in "
          + "through exo.agenda.caldav.server.allowedSchemes / allowedPorts / allowedHosts / allowPrivateAddresses. "
          + "Editing and activating the row both go through the same check.", name, url, e.getMessage());
      return false;
    }
  }

  /**
   * The registrations, seed first. Callable by any authenticated user: the
   * rows hold nothing secret — no credential ever enters this table — and the
   * browser needs the names and URLs to offer the connectors.
   *
   * @return every registration
   */
  /**
   * Whether a stored account is a connection at all - <b>the addon's single
   * definition</b>, which push, inbound, outbound, read, sync, the relay and the
   * connector service all ask rather than restate.
   * <p>
   * It used to be written out in each of them as "a username and a password", and
   * that reading is wrong for a connection whose material the platform produces:
   * there is no password to store, so all seven called such an account
   * disconnected while the screen showed it connected, and nothing ever
   * synchronised. The rule is: an account is named, <i>and</i> either it carries a
   * password or its provider, installed, produces the material on its behalf.
   * <p>
   * A typed account settles on the spot, without reading the registry: this runs
   * on every sweep.
   *
   * @param settings the stored account, possibly null
   * @return true when the account can actually be used
   */
  public boolean isConnected(CaldavUserSetting settings) {
    if (settings == null || StringUtils.isBlank(settings.getUsername())) {
      return false;
    }
    if (StringUtils.isNotBlank(settings.getPassword())) {
      return true;
    }
    try {
      CaldavServer server = settings.getServerId() == null ? resolveServer(null)
                                                           : getServerById(settings.getServerId());
      return server != null && caldavCredentialsResolver != null
          && !caldavCredentialsResolver.isProviderMissing(server.getAuthProviderName())
          && !caldavCredentialsResolver.requiresUserAction(server.getAuthProviderName());
    } catch (ObjectNotFoundException | CalDavException e) {
      // A row pointing at a registration that is gone, or a provider nobody can ask
      // about, is not a connection. Answering false sends the user to reconnect,
      // which is the one thing that can put this right.
      LOG.debug("No usable registration behind the account of server {}", settings.getServerId(), e);
      return false;
    }
  }

  /**
   * Whether each declared provider asks its user for anything, keyed by provider
   * name.
   * <p>
   * This is what a browser needs before showing a connect button: a provider that
   * needs nothing must connect in a click rather than open a form the user cannot
   * fill. Only the providers the registry actually names are answered - a user is
   * entitled to know about the connectors offered to them, not about how the
   * instance configures its providers, whose registry is administrators-only.
   * <p>
   * <b>Silence means ask.</b> A registration naming no provider contributes
   * nothing, and a seam that is absent answers true: a connector list that cannot
   * tell must send the user to a form, never connect on its own. So does a
   * provider that is not installed — an add-on's, while the add-on is not — which
   * the resolver reports once per name rather than failing the whole listing; such a
   * provider is told apart from one that asks by {@link #unavailableProviders()},
   * whose servers cannot be connected at all until it is installed.
   *
   * @return one entry per declared provider name, true when the user must supply
   *         something
   */
  public Map<String, Boolean> connectionRequirements() {
    return getServers().stream()
                       .map(CaldavServer::getAuthProviderName)
                       .filter(StringUtils::isNotBlank)
                       .distinct()
                       .collect(Collectors.toMap(name -> name,
                                                 name -> caldavCredentialsResolver == null
                                                     || caldavCredentialsResolver.isProviderMissing(name)
                                                     || caldavCredentialsResolver.requiresUserAction(name)));
  }

  /**
   * The declared provider names whose credentials provider is not installed — an
   * add-on's, while the add-on is not or has not started yet. A server configured
   * with one of them cannot be connected, by a click or by a form, until it is: its
   * connect refuses before storing anything. This is what lets a browser tell such a
   * server apart from one whose provider asks the user for credentials, which
   * {@link #connectionRequirements()} answers alike.
   *
   * @return the declared provider names that are not installed, empty when the
   *         credentials seam is absent
   */
  public Set<String> unavailableProviders() {
    if (caldavCredentialsResolver == null) {
      return Set.of();
    }
    return getServers().stream()
                       .map(CaldavServer::getAuthProviderName)
                       .filter(StringUtils::isNotBlank)
                       .filter(caldavCredentialsResolver::isProviderMissing)
                       .collect(Collectors.toSet());
  }

  /**
   * The credentials provider an account's registration names, when that provider is
   * not installed: the one state in which no account, typed or provider-backed, can be
   * stored on it.
   *
   * @param serverId registration the account references, or null for the seed row
   * @return the missing provider's name, or null when the registration resolves to
   *         none, names none, or its provider is installed
   */
  public String missingProviderOf(Long serverId) {
    CaldavServer server = resolveServer(serverId);
    if (server == null || caldavCredentialsResolver == null
        || !caldavCredentialsResolver.isProviderMissing(server.getAuthProviderName())) {
      return null;
    }
    return server.getAuthProviderName();
  }

  public List<CaldavServer> getServers() {
    // Decorating changes the object it is given, and the storage's are those it keeps
    return caldavServerStorage.getServers()
                              .stream()
                              .map(this::copyOf)
                              .map(caldavServerQuirkService::decorate)
                              .toList();
  }

  /**
   * One registration by its technical identifier.
   *
   * @param serverId technical identifier of the registration
   * @return the registration
   * @throws ObjectNotFoundException when no registration carries that id
   */
  public CaldavServer getServerById(long serverId) throws ObjectNotFoundException {
    CaldavServer server = caldavServerStorage.getServerById(serverId);
    if (server == null) {
      throw new ObjectNotFoundException("CalDAV server with id " + serverId + " doesn't exist");
    }
    return caldavServerQuirkService.decorate(server);
  }

  /**
   * Which other eXo deployments have been seen writing meeting copies into this
   * server's accounts (EXO-89824) — what the administration drawer shows under
   * the behaviours this server has been seen having.
   *
   * @param serverId technical identifier of the registration
   * @param username the user asking
   * @return the deployments seen writing here, most recently seen first, empty
   *         when none has been
   * @throws IllegalAccessException when the user may not administer servers
   */
  public List<ForeignWriter> getForeignWriters(long serverId, String username) throws IllegalAccessException {
    checkCanEdit(username);
    return caldavServerStorage.getForeignWriters(serverId,
                                                 LocalDate.now(ZoneOffset.UTC).toEpochDay(),
                                                 foreignWriterRetentionDays);
  }

  /**
   * Records that another eXo deployment was seen writing a meeting copy into an
   * account on this server.
   *
   * <p>
   * <b>Called from the inbound pass, and never allowed to matter to it.</b>
   * Nothing is imported, skipped, removed or repaired differently on the
   * strength of this record: what to do with a foreign copy is a product
   * decision nobody has taken, and the wrong one destroys real calendar
   * entries. It is written so that an administrator opening the drawer can see
   * what until now existed only as a line in {@code platform.log}.
   *
   * @param serverId technical identifier of the registration the copy was read
   *          from
   * @param authority how the other deployment names itself in the copies it
   *          writes — host and port, as {@code CaldavInboundService} read it
   *          off the copy's event link
   */
  public void recordForeignWriter(long serverId, String authority) {
    caldavServerStorage.mergeForeignWriter(serverId,
                                           authority,
                                           LocalDate.now(ZoneOffset.UTC).toEpochDay(),
                                           foreignWriterRetentionDays);
  }

  /**
   * The provider configuration of a declared server, as an administration screen
   * may see it: every field except the secret ones, which are never read back on
   * this path, and the keys of the secret fields that have a value stored.
   *
   * @param serverId technical identifier of the registration
   * @param username the user asking, checked against the administration ACL -
   *          reading a technical account is an administration act
   * @return the stored values without any secret and the stored secrets' keys,
   *         both empty when nothing is stored or when the storage is not deployed
   * @throws IllegalAccessException if the user may not administer CalDAV servers
   * @throws ObjectNotFoundException when no registration carries that id
   */
  public CaldavServerProviderConfig getProviderConfig(long serverId, String username) throws IllegalAccessException,
                                                                                        ObjectNotFoundException {
    checkCanEdit(username);
    CaldavServer stored = caldavServerStorage.getServerById(serverId);
    if (stored == null) {
      throw new ObjectNotFoundException("CalDAV server with id " + serverId + " doesn't exist");
    }
    if (providerConfigStorage == null || StringUtils.isBlank(stored.getAuthProviderName())) {
      return CaldavServerProviderConfig.EMPTY;
    }
    ConnectorCredentialsContext context = providerConfigContext(serverId, stored.getAuthProviderName());
    return new CaldavServerProviderConfig(providerConfigStorage.readWithoutSecrets(context),
                                          providerConfigStorage.readStoredSecretKeys(context));
  }


  /**
   * Refuses a write channel the registration's flavour does not allow
   * (EXO-90307, EXO-90730): a server-specific door, such as BlueMind's import
   * API, only speaks that server's endpoints, so on any other server every
   * write through it would fail, and the drawer's radio exists to be that
   * server's kill-switch, not a choice for everybody. The drawer already hides
   * the radio elsewhere; this is the guard the UI is not. Which product a
   * registration stands for, and which channels it allows, is the installed
   * {@link CalendarServerFlavourRegistry}'s answer; with no flavour installed
   * for it, a registration is plain CalDAV.
   *
   * <p>
   * Two shapes of payload, two answers. A payload that <b>states</b> a
   * channel the flavour does not allow is refused — with
   * {@value #WRITE_CHANNEL_NOT_RECOGNISED_MESSAGE} when an installed add-on
   * offers that channel and does not recognise this registration as its own
   * (a BlueMind registration renamed), else with
   * {@value #WRITE_CHANNEL_NOT_SUPPORTED_MESSAGE}: the administrator asked
   * for something this server cannot do, and a 400 they can read beats a row
   * silently written otherwise. A payload that states <b>nothing</b> — a
   * drawer that does not carry the control — while the stored row is on a
   * channel the posted registration's flavour does not allow is reset to
   * CalDAV rather than refused: nobody asked for the impossible, the storage
   * would otherwise keep a channel the server cannot speak, and CalDAV is what
   * the drawer sends explicitly for every other server, so both paths end on
   * the same value.
   *
   * <p>
   * <b>Unless no installed flavour knows the stored channel at all</b> — the
   * add-on that speaks it is not installed. Then the row is not reset, and a
   * payload stating that same stored channel — the drawer states the stored
   * value back on every save — is not refused either: the row keeps its
   * channel, every write on it is refused and reported
   * ({@code CaldavPushService#WRITE_CHANNEL_UNAVAILABLE}), and installing the
   * add-on again resumes it as it was. Switching it to CalDAV behind the
   * administrator's back would make that server receive exactly the CalDAV
   * writes the channel was chosen to avoid.
   *
   * @param server the registration as posted
   * @param stored the registration as stored, or null on a declaration
   * @throws IllegalArgumentException carrying the message code when the
   *           channel is stated and the server cannot speak it
   */
  private void checkWriteChannel(CaldavServer server, CaldavServer stored) {
    WriteChannel stated = server.getWriteChannel();
    if (!acceptsWriteChannel(server, stated)) {
      if (stored != null && stated == stored.getWriteChannel() && noAddOnServes(stated)) {
        warnKeptWithoutAddOn(server, stated);
        return;
      }
      boolean offeredByAnAddOn = stated != null && stated != WriteChannel.CALDAV && !noAddOnServes(stated);
      throw new IllegalArgumentException(offeredByAnAddOn ? WRITE_CHANNEL_NOT_RECOGNISED_MESSAGE : WRITE_CHANNEL_NOT_SUPPORTED_MESSAGE);
    }
    if (stated == null && stored != null && !acceptsWriteChannel(server, stored.getWriteChannel())) {
      if (noAddOnServes(stored.getWriteChannel())) {
        warnKeptWithoutAddOn(server, stored.getWriteChannel());
        return;
      }
      LOG.info("CalDAV server {} is no longer declared as a server that speaks the {} channel; its copies go back through CalDAV",
               server.getId(),
               stored.getWriteChannel());
      server.setWriteChannel(WriteChannel.CALDAV);
    }
  }

  /**
   * Whether no installed add-on knows a write channel at all — its flavour is
   * not installed, or no flavour registry is.
   *
   * @param channel the channel, may be null
   * @return true when no installed flavour allows the channel for any
   *         registration
   */
  private boolean noAddOnServes(WriteChannel channel) {
    return calendarServerFlavourRegistry == null || !calendarServerFlavourRegistry.knows(channel);
  }

  /**
   * Says a registration keeps a write channel no installed add-on serves, so
   * that its refused copies have an explanation in the log.
   *
   * @param server the registration as posted
   * @param channel the channel it keeps
   */
  private void warnKeptWithoutAddOn(CaldavServer server, WriteChannel channel) {
    LOG.warn("CalDAV server {} keeps the {} channel, which no installed add-on serves: its copies are refused until the"
        + " add-on is installed or the server is switched to CalDAV", server.getId(), channel);
  }

  /**
   * Whether a registration may declare a write channel, as the installed
   * flavours answer; without the registry, as plain CalDAV answers.
   *
   * @param server the registration as posted
   * @param channel the channel, may be null
   * @return true when the declaration is acceptable
   */
  private boolean acceptsWriteChannel(CaldavServer server, WriteChannel channel) {
    if (calendarServerFlavourRegistry == null) {
      return channel == null || channel == WriteChannel.CALDAV;
    }
    return calendarServerFlavourRegistry.accepts(server, channel);
  }

  /**
   * Checks the posted configuration against its provider's descriptor, without writing.
   * <p>
   * Before the insert, not after: a setting key carries the registration id, so the
   * configuration can only be written once the row exists - and a refusal then would
   * leave a registration declared with nothing configured, which an administrator
   * answers by declaring a second one.
   *
   * <p>
   * A save that names a provider the registration is not on yet is checked even when it
   * carries no configuration: the row would otherwise move to a provider whose required
   * fields nothing holds. A save that keeps the provider and carries nothing - a rename,
   * an icon - writes no configuration and is not checked.
   *
   * <p>
   * A provider the save moves to must be registered: a name nothing registers has no
   * descriptor, so its configuration would pass as one that asks for nothing, and the
   * registration would then authenticate as nobody.
   *
   * @param server the registration as posted
   * @param stored the registration as stored, null on a creation
   * @throws IllegalArgumentException carrying the storage's message code on a refusal,
   *           or {@value #AUTH_PROVIDER_UNKNOWN_MESSAGE} for a provider nothing registers
   */
  private void validateProviderConfig(CaldavServer server, CaldavServer stored) {
    if (isProviderChange(stored, server) && caldavCredentialsResolver != null
        && !caldavCredentialsResolver.knowsProvider(server.getAuthProviderName())) {
      throw new IllegalArgumentException(AUTH_PROVIDER_UNKNOWN_MESSAGE);
    }
    if (providerConfigStorage == null
        || (MapUtils.isEmpty(server.getProviderConfig()) && !isProviderChange(stored, server))) {
      return;
    }
    try {
      providerConfigStorage.validate(providerConfigContext(server.getId(), server.getAuthProviderName()),
                                     MapUtils.emptyIfNull(server.getProviderConfig()));
    } catch (ConnectorCredentialsException e) {
      logProviderConfigRefusal(server, e);
      throw new IllegalArgumentException(e.getMessage(), e);
    }
  }

  /**
   * Whether the save moves the registration to another provider. A blank posted provider
   * keeps the stored one, as the storage does.
   *
   * @param stored the registration as stored, null on a creation
   * @param server the registration as posted
   * @return true when the posted provider is named and is not the stored one
   */
  private boolean isProviderChange(CaldavServer stored, CaldavServer server) {
    return StringUtils.isNotBlank(server.getAuthProviderName())
        && (stored == null || !StringUtils.equals(stored.getAuthProviderName(), server.getAuthProviderName()));
  }

  /**
   * Writes the provider configuration an administrator just posted, under the
   * registration it belongs to.
   *
   * @param server the registration as stored, for its id and provider name
   * @param values what the drawer posted, possibly null
   * @throws IllegalArgumentException carrying the storage's message code on a refusal
   */
  private void storeProviderConfig(CaldavServer server, Map<String, String> values) {
    if (providerConfigStorage == null || MapUtils.isEmpty(values)) {
      return;
    }
    try {
      providerConfigStorage.store(providerConfigContext(server.getId(), server.getAuthProviderName()), values);
    } catch (ConnectorCredentialsException e) {
      logProviderConfigRefusal(server, e);
      throw new IllegalArgumentException(e.getMessage(), e);
    }
  }

  /**
   * Removes the configuration of the provider a registration is being moved away from.
   * <p>
   * Left alone it would stay under its own key: invisible in every screen, yet a
   * technical login and secret still stored, and back in use the day someone selects
   * that provider again.
   *
   * @param previous the registration as it was stored, possibly null
   * @param server the registration as posted
   */
  private void discardConfigOfProviderBeingLeft(CaldavServer previous, CaldavServer server) {
    if (providerConfigStorage == null || previous == null) {
      return;
    }
    String previousProvider = previous.getAuthProviderName();
    String newProvider = StringUtils.defaultIfBlank(server.getAuthProviderName(), previousProvider);
    if (StringUtils.isNotBlank(previousProvider) && !StringUtils.equals(previousProvider, newProvider)) {
      providerConfigStorage.delete(providerConfigContext(previous.getId(), previousProvider));
    }
  }

  /**
   * Says what was refused, and enough to act on it.
   * <p>
   * Logged because the refusal reaches the browser as a bare 400 whose message code
   * the error body does not carry, which left an administrator - and whoever reads the
   * server afterwards - with nothing at all to go on. The keys are named, never the
   * values: one of them is a password.
   *
   * @param server the registration whose configuration was refused
   * @param e the refusal, carrying its message code
   */
  private void logProviderConfigRefusal(CaldavServer server, ConnectorCredentialsException e) {
    LOG.warn("Provider configuration refused for CalDAV server {} on provider '{}': {} (submitted keys: {})",
             server.getId(),
             server.getAuthProviderName(),
             e.getMessage(),
             server.getProviderConfig() == null ? "none" : server.getProviderConfig().keySet());
  }

  /**
   * The context a configuration is stored under. No username - a registration's
   * configuration is not a user's - and no channel: one configuration serves every
   * channel the registration speaks.
   *
   * @param serverId the registration the configuration belongs to
   * @param providerName the provider whose descriptor the values answer
   * @return the context to hand to the storage
   */
  private ConnectorCredentialsContext providerConfigContext(long serverId, String providerName) {
    return new ConnectorCredentialsContext(serverId,
                                           providerName,
                                           null,
                                           null,
                                           CaldavCredentialsResolver.CONNECTOR_KIND);
  }

  /**
   * Declares a new CalDAV server. The provider name is derived from the row
   * id ({@code agenda.caldavCalendar.<id>}), then the matching agenda remote
   * provider is upserted under that name — which is all agenda needs: its
   * existing enabled-check and connected-provider binding key on the name.
   *
   * @param server registration to create (id and provider name ignored)
   * @param username user declaring the server
   * @return the created registration
   * @throws IllegalAccessException when the user is not a platform administrator
   * @throws IllegalArgumentException when the registration, its name or its
   *           URL is missing
   */
  public CaldavServer createServer(CaldavServer server, String username) throws IllegalAccessException {
    checkCanEdit(username);
    validate(server);
    checkWriteChannel(server, null);
    validateProviderConfig(server, null);
    CaldavServer createdServer = caldavServerStorage.createServer(server, CALDAV_PROVIDER_NAME);
    storeProviderConfig(createdServer, server.getProviderConfig());
    saveAgendaRemoteProvider(createdServer);
    return caldavServerQuirkService.decorate(createdServer);
  }

  /**
   * Updates a declared server: name, description, URL, activation, whether the
   * copies pushed to it carry answer links, and the two lists of behaviours
   * this server is excused for. The provider name never
   * changes, and the activation is propagated to the agenda remote provider —
   * the switch users' connector lists actually read.
   *
   * @param server registration carrying the id to update and the new values
   * @param username user updating the server
   * @return the updated registration
   * @throws IllegalAccessException when the user is not a platform administrator
   * @throws IllegalArgumentException when the registration, its name or its
   *           URL is missing, or, carrying a {@code caldav.server.url.*} code,
   *           when the address changes, or the row is switched on, and the
   *           address is refused
   * @throws ObjectNotFoundException when no registration carries that id
   */
  public CaldavServer updateServer(CaldavServer server, String username) throws IllegalAccessException,
                                                                         ObjectNotFoundException {
    checkCanEdit(username);
    // The address is judged when it changes, or when the edit switches a
    // stored-inactive row on. Re-judging an unchanged one on any other save
    // buys no safety and costs an administrator their settings: the row is
    // already declared and already dialled by every sweep, so refusing the save
    // does not stop a single request - it only blocks renaming a server, or
    // changing its icon, on a deployment whose CalDAV server has always been
    // internal. That is the ordinary case for an on-premises install, and those
    // are the administrators who changed nothing. A hostile address still
    // cannot arrive: it cannot be introduced without editing the field, and
    // editing the field is exactly what is checked. Switching a stored-inactive
    // row on through this edit is checked too, with the same check as
    // setServerActive, so a row cannot be parked and switched on later.
    validateWithoutAddress(server);
    CaldavServer stored = server.getId() > 0 ? caldavServerStorage.getServerById(server.getId()) : null;
    if (stored == null) {
      throw new ObjectNotFoundException("CalDAV server with id " + server.getId() + " doesn't exist");
    }
    if (!StringUtils.equals(stored.getServerUrl(), server.getServerUrl()) || (server.isActive() && !stored.isActive())) {
      checkAddressAllowed(server.getServerUrl());
    }
    // The managed row may not move to a provider that asks each user for
    // something: designating it refused exactly that, and an edit must not be
    // the way around the refusal. Judged on the effective provider - a blank
    // one in the payload keeps the stored provider.
    caldavManagedModeService.checkProviderChangeAllowed(stored.getId(),
                                                        StringUtils.defaultIfBlank(server.getAuthProviderName(),
                                                                                   stored.getAuthProviderName()));
    // Nor may it be deactivated through the edit: the payload carries `active`
    // and the storage writes it, so a PUT with active=false would do what the
    // status toggle refuses. Same rule, same code.
    if (!server.isActive()) {
      caldavManagedModeService.checkServerNotManaged(stored.getId());
    }
    checkWriteChannel(server, stored);
    // A body that states no channel keeps the stored one, and says so before the stamp is
    // taken: fingerprinted as null, it would move the stamp and send every mirror of the
    // server through a settings round that changes nothing.
    if (server.getWriteChannel() == null) {
      server.setWriteChannel(stored.getWriteChannel());
    }
    stampCopySettings(server);
    // Before the row is written, for the reason the create path already carries: the
    // registration and its configuration are two writes, and a refusal on the second
    // would otherwise leave the row on a provider whose configuration was never
    // stored - an authentication nothing can perform, that no screen shows as broken.
    validateProviderConfig(server, stored);
    CaldavServer updatedServer = caldavServerStorage.updateServer(server);
    if (updatedServer == null) {
      throw new ObjectNotFoundException("CalDAV server with id " + server.getId() + " doesn't exist");
    }
    discardConfigOfProviderBeingLeft(stored, server);
    storeProviderConfig(updatedServer, server.getProviderConfig());
    saveAgendaRemoteProvider(updatedServer);
    forgetServerSessions();
    if (isProviderChange(stored, server)) {
      // Every user of the server is disconnected, whoever made the connection: the
      // authentication changed for all of them.
      eventPublisher.publishEvent(new CaldavServerProviderChangedEvent(stored.getId()));
    }
    if (isProviderChange(stored, server) || MapUtils.isNotEmpty(server.getProviderConfig())) {
      // The users managed mode could not connect may have been refused by the
      // authentication this save replaces - another provider, or a configuration
      // written: they are offered the connection again. Any save that carries a
      // configuration counts, a rename included, since the drawer posts the stored
      // values back with every save; a refusal that still holds is recorded again by
      // the user's next attempt.
      eventPublisher.publishEvent(new CaldavServerAuthenticationChangedEvent(stored.getId()));
    }
    return caldavServerQuirkService.decorate(updatedServer);
  }

  /**
   * Refuses an address the platform must not be made to connect to: the one
   * check shared by the status toggle and by an edit that switches a row on.
   *
   * @param serverUrl address to judge
   * @throws IllegalArgumentException carrying a message code when the address
   *           is refused
   */
  private void checkAddressAllowed(String serverUrl) {
    caldavServerUrlValidator.validate(serverUrl);
  }

  /**
   * Activates or deactivates a declared server, propagating the switch to the
   * agenda remote provider so the connector appears in — or leaves — every
   * user's connectors list.
   *
   * @param serverId technical identifier of the registration
   * @param active whether users may connect to this server
   * @param username user flipping the switch
   * @return the updated registration
   * @throws IllegalAccessException when the user is not a platform administrator
   * @throws ObjectNotFoundException when no registration carries that id
   * @throws IllegalArgumentException carrying a message code when the row is
   *           being ACTIVATED and its stored address is one the platform must
   *           not be made to connect to, or {@code caldav.managed.serverInUse}
   *           when the row is the one managed mode synchronises everybody with
   */
  public CaldavServer setServerActive(long serverId, boolean active, String username) throws IllegalAccessException,
                                                                                      ObjectNotFoundException {
    checkCanEdit(username);
    CaldavServer server = getServerById(serverId);
    if (!active) {
      // Deactivating the managed server would leave the users managed mode
      // attaches to it on a server that no longer answers. The mode goes off
      // first, one click above in the same screen.
      caldavManagedModeService.checkServerNotManaged(serverId);
    }
    if (active) {
      // Activation is a write like any other, and the row being activated may
      // predate the address check — a registration stored before EXO-89774, or
      // a seeded default. Checking here is what keeps those from being switched
      // back on unexamined; deactivating is never checked, because taking a bad
      // address out of service must always be possible.
      checkAddressAllowed(server.getServerUrl());
    }
    server.setActive(active);
    // The switch changes nothing a copy carries, so the stamp must come out of
    // this write exactly as it went in. Recomputing it rather than trusting the
    // row read above is the same single path every other write takes.
    stampCopySettings(server);
    CaldavServer updatedServer = caldavServerStorage.updateServer(server);
    // The row can go between the read above and this write — another
    // administrator deleting it, most plausibly. Storage answers that with
    // null, and passing it on threw a NullPointerException out of an
    // endpoint that already declares the honest answer: the registration is
    // not there. Same guard as updateServer, which had it and this did not.
    if (updatedServer == null) {
      throw new ObjectNotFoundException("CalDAV server with id " + serverId + " doesn't exist");
    }
    saveAgendaRemoteProvider(updatedServer);
    // A third writer of the registration row, and the invariant the two
    // Javadoc blocks above state is unconditional: a registration that is
    // written drops the sessions opened under it.
    forgetServerSessions();
    return caldavServerQuirkService.decorate(updatedServer);
  }

  /**
   * Deletes a declared server. Refused — with the number of blocked accounts
   * — while ANY user's connection references the row: deleting under them
   * would silently re-point their stored credentials at whatever the
   * resolution falls back to, which is a different server. The administrator
   * deactivates instead, users disconnect, then the delete goes through.
   * Legacy accounts (no stored reference) never block a delete: they resolve
   * through the seed then the property, exactly as before the registry.
   * Before the row goes, its agenda remote provider is disabled — agenda has
   * no provider-delete API, so disabling is what actually removes the
   * connector from every user's list; the orphaned provider row stays,
   * disabled and invisible.
   *
   * @param serverId technical identifier of the registration
   * @param username user deleting the server
   * @throws IllegalAccessException when the user is not a platform administrator
   * @throws ObjectNotFoundException when no registration carries that id
   * @throws IllegalStateException carrying the message code
   *           {@code caldav.server.referenced:<count>} when connected
   *           accounts still reference the row (the REST layer answers 409)
   * @throws IllegalArgumentException carrying
   *           {@code caldav.managed.serverInUse} when the row is the one
   *           managed mode synchronises everybody with (the REST layer answers
   *           400)
   */
  public void deleteServer(long serverId, String username) throws IllegalAccessException, ObjectNotFoundException {
    checkCanEdit(username);
    CaldavServer server = getServerById(serverId);
    // Before the reference count, and deliberately: managed mode points at
    // this row for the WHOLE instance, including the users who have not
    // connected yet and therefore reference nothing. The count below would let
    // that deletion through on a freshly switched-on instance and leave the
    // setting naming a row that no longer exists.
    caldavManagedModeService.checkServerNotManaged(serverId);
    long references = countServerReferences(serverId);
    if (references > 0) {
      throw new IllegalStateException("caldav.server.referenced:" + references);
    }
    saveAgendaRemoteProvider(new CaldavServer(server.getId(), server.getProviderName(), server.getName(),
                                              server.getDescription(), server.getServerUrl(), false, null, null, null, null,
                                              server.isAnswerLinksInCopy(), null, null, null, null,
                                              server.getCopySettingsUpdated(), server.getMirrorTarget(), null, null,
                                              server.getWriteChannel()));
    // The configuration first, the row second. The two writes share no transaction - the
    // row goes through JPA, the settings through the kernel's own RequestLifeCycle - so
    // the order is the guarantee: a failure here leaves the registration, which an
    // administrator sees and retries. The other way round it would leave a technical
    // secret with no server to reach it from.
    if (providerConfigStorage != null && StringUtils.isNotBlank(server.getAuthProviderName())) {
      providerConfigStorage.delete(providerConfigContext(serverId, server.getAuthProviderName()));
    }
    caldavServerStorage.deleteServer(serverId);
    caldavServerQuirkService.forget(serverId);
    forgetServerSessions();
  }

  /**
   * Drops every server session a flavour keeps — BlueMind's REST sessions
   * among them — because a registration was written or removed under them
   * (EXO-90397).
   *
   * <p>
   * All of them rather than that registration's: a session is keyed by the
   * account it acts as, not by the registration it was opened under, so
   * "this row's sessions" is not a question the store can answer without
   * keeping a second index of it. An administrator's write is rare and the
   * cost is bounded — one login per account that is actually used again —
   * while a session opened under a registration that has since changed its
   * address, its provider or its existence is one nothing should send
   * anywhere.
   *
   * <p>
   * Never fails the write: an administrator saving a server must not be told
   * it failed because a session could not be dropped, and a session left
   * behind expires within the entry's lifetime.
   */
  private void forgetServerSessions() {
    if (calendarServerFlavourRegistry == null) {
      return;
    }
    try {
      calendarServerFlavourRegistry.forgetAllSessions();
    } catch (RuntimeException e) {
      LOG.warn("The kept server sessions could not be dropped after a server registration was written", e);
    }
  }

  /**
   * The users connected to a server, by their identity: what a change of its provider
   * disconnects. The accounts whose stored server id names the row - and, for the row
   * that carries {@link #CALDAV_PROVIDER_NAME}, also the accounts that store no server
   * id: connected before the server list existed, every use resolves them to that row
   * ({@link #resolveServer(Long)} with null), so they are its users too. Only the
   * contexts keyed by an identity id are read: a user can write any key of their own
   * context, keyed by their username, through the platform's generic settings REST, and
   * such a context is no account this registry stored.
   *
   * @param serverId the server
   * @return the technical identity identifiers of its users
   */
  public List<Long> getUserIdentitiesOfServer(long serverId) {
    List<Context> contexts = settingService.getContextsByTypeAndScopeAndSettingName(Context.USER.getName(),
                                                                                    Scope.APPLICATION.getName(),
                                                                                    CaldavConnectorUtils.CALDAV_CONNECTOR_SETTING_SCOPE.getId(),
                                                                                    CaldavConnectorUtils.CALDAV_SERVER_ID_KEY,
                                                                                    0,
                                                                                    Integer.MAX_VALUE);
    List<Long> identities = new ArrayList<>(contexts.stream().filter(context -> NumberUtils.isDigits(context.getId())).filter(context -> {
      SettingValue<?> value = settingService.get(context,
                                                 CaldavConnectorUtils.CALDAV_CONNECTOR_SETTING_SCOPE,
                                                 CaldavConnectorUtils.CALDAV_SERVER_ID_KEY);
      return value != null && value.getValue() != null && String.valueOf(serverId).equals(value.getValue().toString());
    }).map(context -> Long.valueOf(context.getId())).toList());
    CaldavServer defaultRow = caldavServerStorage.getServerByProviderName(CALDAV_PROVIDER_NAME);
    if (defaultRow != null && defaultRow.getId() == serverId) {
      identities.addAll(identitiesWithoutServerId());
    }
    return identities.stream().distinct().toList();
  }

  /**
   * The accounts that hold a CalDAV login and no server id.
   *
   * @return their technical identity identifiers
   */
  private List<Long> identitiesWithoutServerId() {
    return settingService.getContextsByTypeAndScopeAndSettingName(Context.USER.getName(),
                                                                  Scope.APPLICATION.getName(),
                                                                  CaldavConnectorUtils.CALDAV_CONNECTOR_SETTING_SCOPE.getId(),
                                                                  CaldavConnectorUtils.CALDAV_USERNAME_KEY,
                                                                  0,
                                                                  Integer.MAX_VALUE)
                         .stream()
                         .filter(context -> NumberUtils.isDigits(context.getId()))
                         .filter(context -> {
                           SettingValue<?> value = settingService.get(context,
                                                                      CaldavConnectorUtils.CALDAV_CONNECTOR_SETTING_SCOPE,
                                                                      CaldavConnectorUtils.CALDAV_SERVER_ID_KEY);
                           return value == null || value.getValue() == null;
                         })
                         .map(context -> Long.valueOf(context.getId()))
                         .toList();
  }

  /**
   * Counts the connected accounts referencing a registration: the user
   * contexts holding a CaldavServerId setting whose value is this row's id.
   * The enumeration is by setting NAME (the settings API offers no
   * by-value filter), each candidate's value then compared — the same walk
   * email-connector does to find a connector's users. Only the contexts keyed
   * by an identity id are counted, as {@link #getUserIdentitiesOfServer(long)}
   * reads them: a context keyed by a username is no account this registry
   * stored, and no disconnection could clear it from the count.
   *
   * @param serverId technical identifier of the registration
   * @return number of accounts whose stored connection references the row
   */
  public long countServerReferences(long serverId) {
    List<Context> contexts = settingService.getContextsByTypeAndScopeAndSettingName(Context.USER.getName(),
                                                                                    Scope.APPLICATION.getName(),
                                                                                    CaldavConnectorUtils.CALDAV_CONNECTOR_SETTING_SCOPE.getId(),
                                                                                    CaldavConnectorUtils.CALDAV_SERVER_ID_KEY,
                                                                                    0,
                                                                                    Integer.MAX_VALUE);
    return contexts.stream().filter(context -> NumberUtils.isDigits(context.getId())).filter(context -> {
      SettingValue<?> value = settingService.get(context,
                                                 CaldavConnectorUtils.CALDAV_CONNECTOR_SETTING_SCOPE,
                                                 CaldavConnectorUtils.CALDAV_SERVER_ID_KEY);
      return value != null && value.getValue() != null && String.valueOf(serverId).equals(value.getValue().toString());
    }).count();
  }

  /**
   * The stored image of a registration, as a stream the REST layer serves —
   * email-connector's illustration mechanics.
   *
   * @param serverId technical identifier of the registration
   * @return the image stream, or null when the row holds no image
   * @throws ObjectNotFoundException when no registration carries that id
   */
  @SneakyThrows
  public InputStream getServerImageInputStream(long serverId) throws ObjectNotFoundException {
    CaldavServer server = getServerById(serverId);
    if (server.getImageFileId() == null || server.getImageFileId() == 0) {
      return null;
    }
    FileItem fileItem = fileService.getFile(server.getImageFileId());
    if (fileItem == null || fileItem.getAsByte() == null) {
      return null;
    }
    return new ByteArrayInputStream(fileItem.getAsByte());
  }

  /**
   * Resolves the registration a user's account reads and pushes through: the
   * row the account references when it references one and that row still
   * exists, else the seed row, else null. This single resolution rule is
   * shared by the URL resolution below and by the relay's authorization
   * check — the relay refuses any target that is not the row this method
   * answers for the user.
   *
   * @param serverId registration the user's account references, or null
   * @return the resolved registration, or null when the registry answers
   *         nothing
   */
  public CaldavServer resolveServer(Long serverId) {
    if (serverId != null) {
      CaldavServer server = caldavServerStorage.getServerById(serverId);
      if (server != null) {
        return caldavServerQuirkService.decorate(server);
      }
    }
    return caldavServerQuirkService.decorate(caldavServerStorage.getServerByProviderName(CALDAV_PROVIDER_NAME));
  }

  /**
   * Whether a stored account is on this registration: the one {@link #resolveServer(Long)}
   * answers for it. An account naming a row resolves to that row while it exists; one
   * naming none - connected through the legacy connector - or naming a row that is gone
   * resolves to the seed registration. The rule the login-time enrolment and the switch
   * it runs both read (EXO-90836).
   *
   * @param setting the stored account
   * @param serverId the registration
   * @return true when the account is on that registration
   */
  public boolean isOnServer(CaldavUserSetting setting, long serverId) {
    CaldavServer resolved = resolveServer(setting.getServerId());
    return resolved != null && resolved.getId() == serverId;
  }

  /**
   * Resolves the CalDAV base URL a user's account reads and pushes through:
   * the URL of the resolved registration, else null — the caller then falls
   * back to the legacy configuration property, which is today's behaviour
   * for deployments that never touched the registry.
   *
   * @param serverId registration the user's account references, or null
   * @return the resolved base URL, or null when the registry answers nothing
   */
  public String resolveServerUrl(Long serverId) {
    CaldavServer server = resolveServer(serverId);
    return server == null ? null : server.getServerUrl();
  }

  /**
   * Decides the copy-settings stamp a write is to carry, and puts it on the
   * registration about to be saved (EXO-89759).
   *
   * <p>
   * <b>Why it is here and not in the storage.</b> "Has this change to a server
   * to reach the copies already written for it" is a judgement about the
   * domain, and judgements belong to the service. The storage only writes down
   * the answer.
   *
   * <p>
   * <b>Why the stored row is read again.</b> The stamp is never taken from the
   * caller. Trusting the body would let a client set every mirror in the
   * deployment re-comparing its copies by inventing a timestamp, or stop one
   * that owes a round by echoing back an old one. Reading the row that is about
   * to be overwritten is what makes the comparison a comparison.
   *
   * <p>
   * Through the storage rather than {@link #getServerById(long)} deliberately:
   * this needs the row as it is persisted, and a decorated copy of it would
   * compare unequal on fields nobody wrote.
   *
   * <p>
   * A row that cannot be read — deleted between this and the write, most
   * plausibly — leaves the stamp alone, and the write that follows answers the
   * disappearance with the not-found it already declares.
   *
   * @param server the registration about to be written, mutated in place
   */
  private void stampCopySettings(CaldavServer server) {
    if (server == null) {
      return;
    }
    CaldavServer stored = caldavServerStorage.getServerById(server.getId());
    server.setCopySettingsUpdated(CopySettingsFingerprint.stampFor(stored, server, new Date()));
  }

  /**
   * Whether a user may edit the registry: platform administrators only. This
   * is the same gate email-connector's admin registry uses
   * (EmailConnectorService.canEdit), minus its blank-username-passes quirk —
   * an anonymous caller is refused here.
   *
   * @param username user asking to write
   * @return true when the user is a platform administrator
   */
  public boolean canEdit(String username) {
    if (StringUtils.isBlank(username)) {
      return false;
    }
    Identity identity = userAcl.getUserIdentity(username);
    return identity != null && userAcl.isAdministrator(identity);
  }

  /**
   * Refuses the write when the user is not a platform administrator.
   *
   * @param username user asking to write
   * @throws IllegalAccessException when the user is not a platform administrator
   */
  private void checkCanEdit(String username) throws IllegalAccessException {
    if (!canEdit(username)) {
      throw new IllegalAccessException("User " + username + " is not allowed to manage CalDAV servers");
    }
  }

  /**
   * Refuses a registration whose display name or URL is missing, or whose URL
   * is an address the platform must not be made to connect to, with the
   * message codes the REST layer answers 400 with.
   *
   * <p>
   * The address check runs HERE, at declaration time, rather than at
   * synchronisation time: an administrator reading "this address points inside
   * the network" while the drawer is still open can fix it, whereas the same
   * refusal an hour later is an unexplained sync failure nobody attributes to
   * what they typed. See {@link CaldavServerUrlValidator} for what is checked
   * and — as importantly — for what declaration-time validation does not
   * close.
   *
   * @param server registration to validate
   */
  private void validate(CaldavServer server) {
    validateWithoutAddress(server);
    caldavServerUrlValidator.validate(server.getServerUrl());
  }

  /**
   * The mandatory-field half of the checks, without the address check.
   *
   * <p>
   * Split out for the one caller that must not re-judge an unchanged address
   * unless the edit switches the row on — see
   * {@link #updateServer(CaldavServer, String)}.
   *
   * @param server registration to validate
   */
  private void validateWithoutAddress(CaldavServer server) {
    if (server == null) {
      throw new IllegalArgumentException(SERVER_MANDATORY_MESSAGE);
    }
    if (StringUtils.isBlank(server.getName())) {
      throw new IllegalArgumentException(SERVER_NAME_MANDATORY_MESSAGE);
    }
    if (StringUtils.isBlank(server.getServerUrl())) {
      throw new IllegalArgumentException(SERVER_URL_MANDATORY_MESSAGE);
    }
  }

  /**
   * A copy of a registration, every property carried over. The values are
   * shared: whoever changes the copy replaces one, never edits it in place.
   *
   * @param server registration to copy
   * @return the copy
   */
  private CaldavServer copyOf(CaldavServer server) {
    CaldavServer copy = new CaldavServer();
    BeanUtils.copyProperties(server, copy);
    return copy;
  }

  /**
   * Upserts the agenda remote provider a registration is bridged to — by
   * name, which is how agenda's storage upserts — carrying the activation.
   * CalDAV providers are not OAuth ones and hold no API keys, so the upsert
   * overwrites nothing an administrator could have typed on the agenda side.
   *
   * @param server registration whose provider to upsert
   */
  private void saveAgendaRemoteProvider(CaldavServer server) {
    RemoteProvider remoteProvider = new RemoteProvider(0, server.getProviderName(), null, null, server.isActive(), false);
    agendaRemoteEventService.saveRemoteProvider(remoteProvider);
  }
}
