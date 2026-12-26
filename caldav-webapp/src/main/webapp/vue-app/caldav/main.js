/*
 * Copyright (C) 2023 eXo Platform SAS.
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
import './initComponents.js';
import * as agendaCaldavService from './js/agendaCaldavService.js';
import {connectorsBelongOnThisPage, createCaldavConnector, createLegacyCaldavConnector, serverHost} from './caldav-connector/caldavConnector.js';
import {includeServerPresets} from './js/serverPresetRegistry.js';

if (!Vue.prototype.$agendaCaldavService) {
  window.Object.defineProperty(Vue.prototype, '$agendaCaldavService', {
    value: agendaCaldavService,
  });
}

// getting language of the PLF
const lang = eXo.env.portal.language || 'en';
// init Vue app when locale resources are ready
const url = `${eXo.env.portal.context}/${eXo.env.portal.rest}/i18n/bundle/locale.portlet.Caldav-${lang}.json`;

if (extensionRegistry) {
  const components = extensionRegistry.loadComponents('AgendaConnectors');
  if (components && components.length > 0) {
    components.forEach(cmp => {
      Vue.component(cmp.componentName, cmp.componentOptions);
    });
  }
}
const vuetify = new Vuetify(eXo.env.portal.vuetifyPreset);

// The Caldav bundle, merged into the SHARED VueI18n instance. Named rather
// than fired-and-forgotten: this module's admin section renders inside the
// AGENDA admin portlet, whose portlet.xml declares only the Agenda bundle —
// caldav's keys reach that page through this merge and nothing else. The
// section (below) waits on it, because its table headers are resolved once,
// in created(), and a header translated after that stays a raw key forever.
const i18nPromise = exoi18n.loadLanguageAsync(lang, url);

document.addEventListener('open-caldav-connector-settings-drawer',function(event) {
  const appId = 'agendaConnectorSettingsDrawer';
  const appElement = document.getElementById(appId);
  appElement.appendChild(document.createElement('div'));
  exoi18n.loadLanguageAsync(lang, url).then(i18n => {
    Vue.createApp({
      // Which declared server the clicked connector fronts: the drawer probes
      // the typed credentials against ITS URL and stores ITS id beside them.
      // A legacy connector dispatches no detail and the drawer behaves as it
      // always has.
      data: () => ({server: event && event.detail || null}),
      template: '<caldav-agenda-connectors :server="server" />',
      vuetify,
      i18n
    }, `#${appId}>div`, 'Agenda Connectors Settings');
  });
});

// The bundle is the only thing awaited before the sections; the descriptors also
// carry the user's managed-mode verdict (EXO-90836), read below with the registry.
const readyPromise = i18nPromise.catch(() => null);

// The servers section waits, besides the bundle, for the server presets
// add-ons contribute (EXO-90730): its drawer reads them to offer a product's
// preset and its write channel, and a module that has not run yet has
// registered nothing. Bounded, so that a contribution that never answers
// delays the section rather than hiding it; and awaited by this section
// alone, never by the user's rows or the agenda connectors.
const PRESETS_WAIT_MS = 5000;
const adminReadyPromise = Promise.all([readyPromise,
  Promise.race([includeServerPresets(), new Promise(resolve => window.setTimeout(resolve, PRESETS_WAIT_MS))])]);

// The CalDAV servers section of the agenda administration page, and the rows
// nested under My Calendars. Registered once the Caldav bundle is merged (a
// failed bundle fetch still registers — raw keys beat a missing section) and
// then the refresh event the pages listen to, since the module may run before
// or after the app is created and whichever side arrives second finds the
// other.
adminReadyPromise.then(() => {
  // Ranked first on the page, ahead of agenda's own built-in sections (the
  // connectors table at 20, the embed-map settings at 30): the connectors
  // table's CalDAV rows are DERIVED from this registry, so declaring the
  // servers comes before enabling them. This rank only orders anything
  // because agenda stopped hardcoding its two sections before the extension
  // loop and gave them ranks of their own (EXO-89757) — before that, this
  // section was sorted against nothing and always landed last.
  extensionRegistry.registerExtension('agenda-admin-settings', 'sections', {
    id: 'caldavServers',
    rank: 20,
    vueComponent: Vue.options.components['caldav-admin-servers-section'],
  });
  document.dispatchEvent(new CustomEvent('agenda-admin-sections-refresh'));
}).catch(error => {
  // Registering the section failed: say so rather than lose the error, as the page
  // then simply shows no CalDAV servers section.
  console.error('The CalDAV administration section could not be registered', error);
});

readyPromise.then(() => {
  // The user-settings row, ranked to land between the connected account and
  // the copy switch: what it offers back is a calendar of that account, so it
  // reads as part of it rather than as a fourth unrelated setting. The row
  // draws nothing when no calendar is hidden, which is the usual case.
  extensionRegistry.registerExtension('agenda-user-settings', 'sections', {
    id: 'caldavHiddenCalendars',
    rank: 30,
    vueComponent: Vue.options.components['caldav-hidden-calendars-section'],
  });
  // Just above the hidden calendars, and for the same reason it sits where it
  // does: a calendar that cannot synchronise is a problem with the account
  // the row above it describes, and the user reads down from there.
  extensionRegistry.registerExtension('agenda-user-settings', 'sections', {
    id: 'caldavCalendarStates',
    rank: 29,
    vueComponent: Vue.options.components['caldav-calendar-states-section'],
  });
  // Above the calendars that cannot synchronise, and for the same reason that
  // one sits above the hidden calendars: this row says a meeting the user
  // created is not on their server yet, which is the most urgent of the three
  // and the one they are most likely to have come to the page about. Absent
  // whenever nothing is outstanding, which is the usual case (EXO-89803).
  extensionRegistry.registerExtension('agenda-user-settings', 'sections', {
    id: 'caldavPendingCopies',
    rank: 28,
    vueComponent: Vue.options.components['caldav-pending-copies-section'],
  });
  // Just under the hidden calendars: pointing a phone at the account is an
  // offer, not a problem, so it comes after the rows that name problems. In
  // the healthy case both problem rows are absent and this is the only
  // nested row under My Calendars. Shown only when an account is connected —
  // there is nothing to set up otherwise.
  extensionRegistry.registerExtension('agenda-user-settings', 'sections', {
    id: 'caldavDeviceSetup',
    rank: 31,
    vueComponent: Vue.options.components['caldav-device-setup-section'],
  });
  document.dispatchEvent(new CustomEvent('agenda-user-sections-refresh'));
}).catch(error => {
  // Registering the section failed: say so rather than lose the error, as the page
  // then simply shows no CalDAV row in the user settings.
  console.error('The CalDAV user settings section could not be registered', error);
});

// One agenda connector per ACTIVE declared server, its label merged into the
// shared i18n instance under the provider name the agenda UIs translate.
// When the registry answers nothing — an empty registry with no legacy
// property, or the REST failing — the single legacy connector is registered
// exactly as before this section existed.
//
// This is the ONE writer of the CalDAV descriptors agenda reads.
readyPromise
  // Nothing is asked where no connector is registered: a space's agenda
  .then(() => connectorsBelongOnThisPage() && Promise.all([agendaCaldavService.getCaldavServers(),
    // Which connectors ask their user for anything. Fetched
    // beside the registry rather than per connector, and
    // failing to an empty map: a requirement nobody could
    // read must leave every button opening its drawer.
    agendaCaldavService.getConnectionRequirements().catch(() => ({})),
    // Which providers are not installed, failing to none: the server then
    // refuses the connection itself, and only the drawer's warning is lost.
    agendaCaldavService.getUnavailableProviders().catch(() => []),
    // Whether managed mode keeps this user on the designated server, failing to
    // not managed: the server then refuses the changes it locks, and only the
    // hidden affordances are lost.
    agendaCaldavService.getManagedModeForMe().catch(() => null)]))
  .then(answers => {
    // Not on a space's agenda (EXO-90383): a connector is the viewer's own
    // account, and a space's agenda shows the space's calendars alone
    if (!answers) {
      return null;
    }
    const [servers, requirements, unavailableProviders, managedForMe] = answers;
    const activeServers = (servers || []).filter(server => server.active);
    if (!activeServers.length) {
      extensionRegistry.registerExtension('agenda', 'connectors', createLegacyCaldavConnector(managedForMe));
      return;
    }
    const labels = {};
    activeServers.forEach((server, index) => {
      extensionRegistry.registerExtension('agenda', 'connectors',
        createCaldavConnector(server, index, requirements, unavailableProviders, managedForMe));
      labels[server.providerName] = server.name;
      // The secondary line of the connect-drawer row: the admin's words when
      // there are some, else the host — always present, and the thing that
      // actually tells two look-alike CalDAV rows apart.
      labels[`${server.providerName}.description`] = server.description || serverHost(server.serverUrl);
    });
    return i18nPromise.then(i18n => i18n.mergeLocaleMessage(lang, labels));
  })
  .catch(() => connectorsBelongOnThisPage()
    && extensionRegistry.registerExtension('agenda', 'connectors', createLegacyCaldavConnector()))
  .finally(() => document.dispatchEvent(new CustomEvent('agenda-connectors-refresh')));

