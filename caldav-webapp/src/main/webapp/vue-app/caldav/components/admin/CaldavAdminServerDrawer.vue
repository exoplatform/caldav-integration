<!--
Copyright (C) 2026 eXo Platform SAS.

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU Affero General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU Affero General Public License for more details.

You should have received a copy of the GNU Affero General Public License
along with this program. If not, see <http://www.gnu.org/licenses/>.
-->
<template>
  <exo-drawer
    id="caldavServerDrawer"
    ref="caldavServerDrawer"
    v-model="caldavServerDrawer"
    :loading="loading"
    right
    allow-expand
    @closed="close">
    <template #title>
      <span>{{ drawerTitle }}</span>
    </template>
    <template v-if="caldavServerDrawer" #content>
      <form
        ref="adminServerForm"
        class="mx-5 mt-5"
        @submit.stop.prevent="0">
        <!--
          Offered on a declaration only. Editing a row is not the moment to
          overwrite what somebody already decided about it with what we happen
          to know about a server of that name.
        -->
        <caldav-admin-server-preset-select
          v-if="!server.id"
          @preset="applyPreset" />
        <div v-if="server.id" class="caldav-admin-server-drawer-name text-body font-weight-bold mb-4">
          {{ server.name }}
        </div>
        <div class="text-body font-weight-bold mb-3">
          {{ $t('caldav.admin.servers.drawer.updateTheIcon') }}
        </div>
        <caldav-admin-server-image-input
          v-model="server.imageUploadId"
          :server="server"
          class="mb-7"
          @icon="server.icon = $event"
          @reset="resetImage" />
        <v-label for="caldavServerName">
          <span class="text-body font-weight-bold">{{ $t('caldav.admin.servers.name') }}</span>
        </v-label>
        <v-text-field
          id="caldavServerName"
          v-model="server.name"
          :placeholder="$t('caldav.admin.servers.name.placeholder')"
          :aria-label="$t('caldav.admin.servers.name')"
          class="width-auto flex-grow-1 mt-3 mb-7 pt-0"
          name="caldavServerName"
          type="text"
          maxlength="250"
          required="required"
          outlined
          dense />
        <v-list-item-title class="pa-0 mt-7 mb-4 text-title">
          {{ $t('caldav.admin.servers.drawer.caldavSettings') }}
        </v-list-item-title>
        <v-list-item class="pa-0 mb-5" dense>
          <v-list-item-content class="py-0">
            <v-list-item-title class="text-body font-weight-bold my-0">
              {{ $t('caldav.admin.servers.url') }}
            </v-list-item-title>
            <v-text-field
              v-model="server.serverUrl"
              :aria-label="$t('caldav.admin.servers.url')"
              :placeholder="urlPlaceholder"
              class="pt-3"
              type="text"
              maxlength="1000"
              required="required"
              outlined
              dense
              hide-details />
            <div class="text-subtitle mt-1 mb-2">
              {{ $t('caldav.admin.servers.url.hint') }}
            </div>
            <div class="text-subtitle mb-2">
              {{ $t('caldav.admin.servers.url.reachabilityHint') }}
            </div>
          </v-list-item-content>
        </v-list-item>
        <v-list-item class="pa-0" dense>
          <v-list-item-content class="py-0">
            <v-list-item-title class="text-body font-weight-bold my-0">
              {{ $t('caldav.admin.servers.description') }}
            </v-list-item-title>
            <v-text-field
              v-model="server.description"
              :aria-label="$t('caldav.admin.servers.description')"
              :placeholder="$t('caldav.admin.servers.description.placeholder')"
              class="pt-3"
              type="text"
              maxlength="500"
              outlined
              dense />
          </v-list-item-content>
        </v-list-item>
        <v-list-item-title class="pa-0 mt-7 mb-4 text-title">
          {{ $t('caldav.admin.servers.copies.title') }}
        </v-list-item-title>
        <v-list-item class="pa-0 mb-5" dense>
          <v-list-item-content class="py-0">
            <div class="d-flex align-center">
              <div class="flex-grow-1 text-start text-body font-weight-bold">
                {{ $t('caldav.admin.servers.answerLinks.label') }}
              </div>
              <v-switch
                v-model="server.answerLinksInCopy"
                :aria-label="$t('caldav.admin.servers.answerLinks.label')"
                class="ma-0 pa-0"
                hide-details />
            </div>
            <!--
              The hint says what to weigh, not what the switch does: whether a
              client shows its own Accept button is the client's decision and
              can never be derived here, so the administrator is the only one
              who can answer it — and is told what happens when neither side
              offers anything.
            -->
            <div class="text-subtitle mt-1">
              {{ $t('caldav.admin.servers.answerLinks.hint') }}
            </div>
          </v-list-item-content>
        </v-list-item>
        <!--
          Where the copies land, under the same heading as what they carry:
          both are decisions about the document eXo writes into somebody's
          calendar, and an administrator weighing one is weighing the other.
        -->
        <caldav-admin-server-mirror-target-select
          v-model="server.mirrorTarget"
          :stored-value="storedMirrorTarget" />
        <!--
          Through which door the copies are written, under the same heading:
          on BlueMind a CalDAV write makes the server schedule the meeting
          itself, and this radio is what turns that off - and back on
          (EXO-90307).
        -->
        <caldav-admin-server-write-channel-select
          v-if="offersWriteChannel"
          v-model="server.writeChannel" />
        <!--
          Always rendered, empty or not. Two drawers with different SHAPES teach
          an administrator nothing: on a server that has shown nothing, a missing
          section reads as "unsupported here" or "not implemented" rather than as
          the good news it is. The empty state says which.
        -->
        <v-list-item-title class="pa-0 mt-7 mb-2 text-title">
          {{ $t('caldav.admin.servers.quirks.title') }}
        </v-list-item-title>
        <div class="text-subtitle mb-4">
          {{ observedQuirks.length && $t('caldav.admin.servers.quirks.subtitle')
            || $t('caldav.admin.servers.quirks.none') }}
        </div>
        <v-list-item
          v-for="quirk in observedQuirks"
          :key="quirk.key"
          class="pa-0 mb-4"
          dense>
          <v-list-item-content class="py-0">
            <div class="d-flex align-start">
              <v-checkbox
                v-model="quirk.excused"
                :aria-label="$t(quirk.labelKey, {0: quirk.property})"
                class="ma-0 pa-0 me-2"
                hide-details />
              <div class="flex-grow-1 text-start">
                <div :class="quirk.warning && 'error--text font-weight-bold' || ''">
                  <v-icon
                    v-if="quirk.warning"
                    class="me-1"
                    color="error"
                    size="16">
                    fas fa-exclamation-triangle
                  </v-icon>
                  {{ $t(quirk.labelKey, {0: quirk.property}) }}
                </div>
                <div
                  :class="quirk.warning && 'text-subtitle-font-size error--text' || 'text-subtitle'"
                  class="mt-1">
                  {{ $t(quirk.costKey, {0: quirk.property}) }}
                </div>
                <!--
                  A quirk that changes what eXo WRITES says so, in its own
                  line, above the count. Most boxes here only change what eXo
                  notices and are reversible with no trace; this one alters the
                  document that lands in somebody's calendar, and a box that
                  does that must not look like a box that does not.
                -->
                <div
                  v-if="quirk.changesWhatIsWritten"
                  class="text-subtitle font-weight-bold mt-1">
                  <v-icon class="me-1" size="14">fas fa-pen</v-icon>
                  {{ $t('caldav.admin.servers.quirks.changesWhatIsWritten') }}
                </div>
                <div class="text-subtitle mt-1">
                  {{ $t(quirk.seenKey, {0: quirk.count}) }}
                </div>
              </div>
            </div>
          </v-list-item-content>
        </v-list-item>
        <!--
          Another eXo deployment writing into the same accounts (EXO-89824).
          Its own section and not an entry in the list above: that list is
          behaviours of the SERVER, each excusable by a tick, and this is
          neither something the server does nor anything to excuse. No
          checkbox, and no control of any kind - nothing is imported, removed
          or repaired differently on the strength of it, and the resolution is
          an environment one the wording states.

          Always rendered, empty or not, for the reason the section above
          gives: a missing section reads as "not checked" rather than as the
          good news it is.
        -->
        <v-list-item-title class="pa-0 mt-7 mb-2 text-title">
          {{ $t('caldav.admin.servers.foreignWriters.title') }}
        </v-list-item-title>
        <div class="text-subtitle mb-4">
          {{ foreignWriters.length && $t('caldav.admin.servers.foreignWriters.subtitle')
            || $t('caldav.admin.servers.foreignWriters.none') }}
        </div>
        <v-list-item
          v-for="writer in foreignWriters"
          :key="writer.authority"
          class="pa-0 mb-4"
          dense>
          <v-list-item-content class="py-0">
            <div class="d-flex align-start">
              <v-icon
                class="me-2 mt-1"
                color="warning"
                size="16">
                fas fa-exclamation-triangle
              </v-icon>
              <div class="flex-grow-1 text-start">
                <div class="font-weight-bold">
                  {{ writer.authority }}
                </div>
                <div class="text-subtitle mt-1">
                  {{ $t('caldav.admin.servers.foreignWriters.cost') }}
                </div>
                <div class="text-subtitle mt-1">
                  {{ $t('caldav.admin.servers.foreignWriters.lastSeen', {0: lastSeenOn(writer)}) }}
                </div>
              </div>
            </div>
          </v-list-item-content>
        </v-list-item>
        <div
          v-if="foreignWriters.length"
          class="text-subtitle mb-2">
          {{ $t('caldav.admin.servers.foreignWriters.resolution') }}
        </div>
        <!-- How this server authenticates. One section, two halves: the
             provider is chosen here, and whatever that provider needs
             configured is drawn by commons-exo's generic renderer from the
             descriptor the provider publishes - so a new provider adds fields
             to this drawer without a line changing in it. -->
        <template v-if="providerSelectable">
          <v-list-item-title class="pa-0 mt-7 mb-4 text-title">
            {{ $t('caldav.admin.servers.drawer.authentication') }}
          </v-list-item-title>
          <v-label for="caldavServerAuthProvider">
            <span class="text-body font-weight-bold">{{ $t('caldav.admin.servers.drawer.authProvider') }}</span>
          </v-label>
          <v-select
            id="caldavServerAuthProvider"
            ref="caldavServerAuthProvider"
            v-model="server.authProviderName"
            :items="providerItems"
            name="caldavServerAuthProvider"
            class="pt-0 mt-2 mb-3"
            item-text="text"
            item-value="value"
            outlined
            dense
            @change="providerConfig = {}" />
        </template>
        <provider-config-fields
          v-model="providerConfig"
          :fields="selectedProviderFields"
          :stored-secret-keys="storedSecretKeys"
          :stored-values="storedProviderConfig.values"
          @valid="providerConfigValid = $event" />
      </form>
    </template>
    <template #footer>
      <div class="d-flex">
        <v-spacer />
        <v-btn
          class="btn"
          @click="close">
          {{ $t('caldav.admin.servers.drawer.cancel') }}
        </v-btn>
        <v-btn
          :disabled="disabled"
          class="btn btn-primary ms-5"
          @click="saveServer">
          {{ drawerButtonLabel }}
        </v-btn>
      </div>
      <!--
        Moving the server to another provider disconnects every user of it:
        said, with how many, in the platform's confirmation before anything is
        stored.
      -->
      <confirm-dialog
        ref="disconnectionConfirm"
        :title="$t('caldav.admin.servers.drawer.disconnection.title')"
        :message="disconnectionConfirmMessage"
        :ok-label="$t('caldav.admin.servers.drawer.disconnection.confirm')"
        :cancel-label="$t('caldav.admin.servers.drawer.disconnection.cancel')"
        @ok="saveServer(true)" />
    </template>
  </exo-drawer>
</template>

<script>
import {applyExcusals, describeQuirk} from '../../js/serverQuirks.js';
import {DEFAULT_MIRROR_TARGET, mirrorTargetOf} from '../../js/mirrorTargets.js';
import {DEFAULT_WRITE_CHANNEL, offersWriteChannel, writeChannelOf, writeChannelToSave} from '../../js/writeChannels.js';

export default {
  data: () => ({
    /** The provider the server is stored with, as opened: what a change of provider is judged against. */
    storedProviderName: '',
    /** How many users the provider change being confirmed disconnects, for the confirmation's message. */
    pendingDisconnections: 0,
    caldavServerDrawer: false,
    loading: false,
    /**
     * The destination the registration was opened on, or null on a
     * declaration. Kept beside the edited value rather than derived from it,
     * because a change is only visible against what is stored — and it is what
     * decides whether the drawer says the copies are about to move.
     */
    storedMirrorTarget: null,
    // The address shape the chosen preset expects. Null until one is chosen,
    // and back to null on every close, so the generic shape is what an
    // untouched declaration shows.
    presetUrlPlaceholder: null,
    server: {
      id: '',
      name: '',
      description: '',
      serverUrl: '',
      active: true,
      icon: '',
      imageUploadId: null,
      imageFileId: null,
      imageUrl: null,
      // On by default, matching the registry: a server declared here writes
      // the answer links unless its administrator says otherwise.
      answerLinksInCopy: true,
      ignoredProperties: null,
      droppedProperties: null,
      omittedProperties: null,
      // Stated, never absent. The registry reads a missing destination as
      // "not stated" and keeps whatever the row already had, which was the
      // right reading only while no drawer carried the control.
      mirrorTarget: DEFAULT_MIRROR_TARGET,
      // Stated for the same reason as the destination above (EXO-90307).
      writeChannel: DEFAULT_WRITE_CHANNEL,
      observedQuirks: [],
    },
    // The behaviours this server has been seen doing, as the drawer edits
    // them. Copied out of the row on open so an abandoned drawer leaves the
    // registration untouched, exactly like every other field here.
    observedQuirks: [],
    // The other eXo deployments seen writing meeting copies into this server's
    // accounts (EXO-89824). Read on open, never edited and never saved: it is
    // what the inbound pass observed, not a setting.
    foreignWriters: [],
    // The registered credentials providers, as the REST endpoint describes
    // them: a name and the fields each one wants configured.
    providers: [],
    // What the drawer is editing for the selected provider. Read back without
    // any secret, so a secret field shows empty and an unrelated save leaves
    // the stored one alone.
    providerConfig: {},
    // What the server holds for the stored provider, as opened: its non-secret values
    // and which of its secrets have a value. Kept apart from providerConfig, which the
    // administrator edits, because the secret fields compare against it.
    storedProviderConfig: {values: {}, storedSecretKeys: []},
    // Whether the selected provider's required fields are all filled. The drawer does
    // not know what those fields are - the renderer tells it, so the save button can
    // be disabled without this file learning anything about any provider.
    providerConfigValid: true,
  }),
  computed: {
    /**
     * The secrets stored for the provider being edited. None once another provider is
     * selected: what is stored belongs to the stored provider, and the new one has
     * nothing yet, so its required secret must be typed.
     *
     * @returns {Array} the keys of the stored secret fields
     */
    storedSecretKeys() {
      return this.changesProvider() ? [] : this.storedProviderConfig.storedSecretKeys || [];
    },
    disconnectionConfirmMessage() {
      const count = this.pendingDisconnections === 1
        ? this.$t('caldav.admin.servers.drawer.disconnection.one')
        : this.$t('caldav.admin.servers.drawer.disconnection.many', {0: this.pendingDisconnections});
      const warning = this.$t('agenda.caldavCalendar.disconnect.warning', {0: this.server.name || ''});
      return `${count} ${warning} ${this.$t('caldav.admin.servers.drawer.disconnection.question')}`;
    },
    /**
     * Whether the write-channel radio is shown: a BlueMind-only choice
     * (EXO-90307), offered when the name says BlueMind or the row is already
     * on the import channel. See `writeChannels.offersWriteChannel`.
     *
     * @returns {Boolean} true when the control is rendered
     */
    offersWriteChannel() {
      return offersWriteChannel(this.server);
    },
    disabled() {
      return !this.server.name || !this.server.serverUrl || !this.providerConfigValid;
    },
    /**
     * Whether the provider choice is worth showing. With a single provider
     * registered - the state before EXO-89646 ships the sudo one - a select
     * with one entry is noise, and the registration keeps the default it has.
     *
     * @returns {boolean} true when more than one provider is registered
     */
    providerSelectable() {
      return this.providers.length > 1;
    },
    /**
     * The provider choices, labelled through i18n so a provider name stays a
     * technical key.
     *
     * @returns {Array} items for the provider select
     */
    providerItems() {
      return this.providers.map(provider => ({
        text: this.$t(`credentials.provider.${provider.name}`),
        value: provider.name,
      }));
    },
    /**
     * The configuration fields the selected provider publishes, or none when it
     * publishes none - which is the case of the personal provider.
     *
     * @returns {Array} the selected provider's field descriptors
     */
    selectedProviderFields() {
      const selected = this.providers.find(provider => provider.name === this.server.authProviderName);
      return selected && selected.fields || [];
    },
    /**
     * The address shape shown in the URL field: the chosen preset's, else the
     * generic one. The shape is the hint — an administrator recognises the
     * form of their own address faster than they read a sentence about it.
     *
     * @returns {String} the placeholder for the server URL field
     */
    urlPlaceholder() {
      return this.presetUrlPlaceholder || this.$t('caldav.admin.servers.url.placeholder');
    },
    drawerTitle() {
      return this.server.id && this.$t('caldav.admin.servers.drawer.editServer.title')
        || this.$t('caldav.admin.servers.drawer.add.title');
    },
    drawerButtonLabel() {
      return this.server.id && this.$t('caldav.admin.servers.drawer.save')
        || this.$t('caldav.admin.servers.drawer.add');
    }
  },
  created() {
    this.$root.$on('open-caldav-server-drawer', this.open);
    // Once for the drawer's life: the registered providers change with what is
    // deployed, not with what the administrator is editing. A failure here is
    // not worth an alert - the section simply does not appear, and the
    // registration keeps the provider it has.
    this.$credentialsProviderService.getCredentialsProviders()
      .then(providers => this.providers = providers)
      .catch(() => this.providers = []);
  },
  methods: {
    /**
     * Opens the drawer, empty for a declaration, on a copy of the row for an
     * edit — an abandoned drawer leaves the table untouched.
     *
     * @param {Object} server the row to edit, or nothing to declare a new one
     * @returns {void}
     */
    open(server) {
      if (server) {
        this.server = { ...server };
      }
      this.storedProviderName = server && server.id && server.authProviderName || '';
      this.pendingDisconnections = 0;
      // Normalised on the way in, and remembered as it was stored. A row saved
      // before this control existed carries no destination at all; showing it
      // as three empty radios would let a save state a destination the
      // administrator never chose.
      this.server.mirrorTarget = mirrorTargetOf(this.server.mirrorTarget);
      this.storedMirrorTarget = this.server.id && this.server.mirrorTarget || null;
      this.server.writeChannel = writeChannelOf(this.server.writeChannel);
      this.observedQuirks = (this.server.observedQuirks || []).map(describeQuirk);
      this.providerConfig = {};
      this.storedProviderConfig = {values: {}, storedSecretKeys: []};
      this.foreignWriters = [];
      if (this.server.id) {
        // On a failure nothing reads as stored: a secret is then asked for rather
        // than assumed. The drawer opens without waiting for the read, so an
        // answer that arrives once another server is open is dropped: it would
        // tell that server's form what this one stores.
        const serverId = this.server.id;
        this.$agendaCaldavService.getCaldavServerProviderConfig(serverId)
          .then(stored => {
            if (this.server.id !== serverId) {
              return;
            }
            this.storedProviderConfig = {values: stored?.values || {}, storedSecretKeys: stored?.storedSecretKeys || []};
            this.providerConfig = {...this.storedProviderConfig.values};
          })
          .catch(() => {
            if (this.server.id !== serverId) {
              return;
            }
            this.storedProviderConfig = {values: {}, storedSecretKeys: []};
            this.providerConfig = {};
          });
        // Read on its own, and its failure kept to itself: the section is
        // evidence about the environment, and a drawer that would not open
        // because that read failed is a drawer nobody can save a server with.
        this.$agendaCaldavService.getCaldavServerForeignWriters(this.server.id)
          .then(writers => this.foreignWriters = writers || [])
          .catch(() => this.foreignWriters = []);
      }
      this.$refs.caldavServerDrawer.open();
    },
    /**
     * The day a deployment's copy was last read here, in the reader's own
     * locale.
     *
     * <p>A date and not a time: the value is day-grained by construction, and
     * rendering a moment inside the day would state a precision the record
     * does not hold.</p>
     *
     * @param {Object} writer one entry of the list
     * @returns {String} the date, or an empty string when the entry carries
     *          none
     */
    lastSeenOn(writer) {
      if (!writer || !writer.lastSeen) {
        return '';
      }
      // The locale off the component and not off the eXo global, and guarded:
      // a render that throws does not fail loudly, it silently keeps whatever
      // the section drew last — which here is the empty state, so a drawer
      // would go on saying "nothing seen" while holding a finding. In UTC: the
      // value is the start of a UTC day, which a local rendering would show as
      // the day before anywhere west of UTC.
      const when = new Date(writer.lastSeen);
      const locale = this.$i18n && this.$i18n.locale;
      return locale && when.toLocaleDateString(locale, {timeZone: 'UTC'}) || when.toLocaleDateString([], {timeZone: 'UTC'});
    },
    /**
     * Folds the drawer's ticks back into the lists the registration is saved
     * with.
     *
     * <p>A method of its own so the round trip can be exercised through the
     * component - the layer where the last regression lived - and not only
     * through the module underneath it.</p>
     *
     * @returns {void}
     */
    applyTicks() {
      applyExcusals(this.server, this.observedQuirks);
    },
    /**
     * Closes the drawer, dropping whatever was typed.
     *
     * @returns {void}
     */
    close() {
      this.storedProviderName = '';
      this.pendingDisconnections = 0;
      this.presetUrlPlaceholder = null;
      this.server = {
        id: '',
        name: '',
        description: '',
        serverUrl: '',
        active: true,
        icon: '',
        imageUploadId: null,
        imageFileId: null,
        imageUrl: null,
        answerLinksInCopy: true,
        ignoredProperties: null,
        droppedProperties: null,
        omittedProperties: null,
        mirrorTarget: DEFAULT_MIRROR_TARGET,
        writeChannel: DEFAULT_WRITE_CHANNEL,
        observedQuirks: [],
      };
      this.observedQuirks = [];
      this.foreignWriters = [];
      this.storedMirrorTarget = null;
      // Not kept between two openings: it holds what an administrator typed for
      // one registration, and the next one they open is not the same one.
      this.providerConfig = {};
      this.storedProviderConfig = {values: {}, storedSecretKeys: []};
      this.$refs.caldavServerDrawer.close();
    },
    /**
     * Forgets the stored image so the save removes it, going back to the
     * font icon.
     *
     * @returns {void}
     */
    resetImage() {
      this.server.imageUrl = null;
      this.server.imageFileId = null;
    },
    /**
     * Copies a chosen preset's values into the declaration being written.
     *
     * A copy, not a link: what lands here is the row's own value from now on.
     * The administrator may change any of it before saving and it stays
     * changed, and a later build that learns something new about that server
     * never reaches a row already declared — it reaches the administrator
     * instead, through what the sweep observes on their own server.
     *
     * The whole set of preset-owned fields is assigned every time, empty ones
     * included, so choosing a second preset replaces the first rather than
     * leaving half of it behind.
     *
     * @param {Object} preset the chosen preset's values and address shape
     * @returns {void}
     */
    applyPreset(preset) {
      this.presetUrlPlaceholder = preset.urlPlaceholder;
      this.server = Object.assign({}, this.server, preset.values);
    },
    /**
     * Whether saving would move an existing server to another provider: a blank
     * provider keeps the stored one, as the server reads it.
     *
     * @returns {Boolean} true when the provider in force changes
     */
    changesProvider() {
      const chosen = this.server.authProviderName || this.storedProviderName;
      return !!this.server.id && !!this.storedProviderName && chosen !== this.storedProviderName;
    },
    /**
     * Counts, before anything is stored, the users a provider change disconnects, and
     * opens the confirmation when there are any: a provider change disconnects every
     * user of the server, and the administrator is told how many first.
     *
     * @returns {Promise<Boolean>} true when the save waits for the administrator, or
     *          stops because the count failed
     */
    async holdsForDisconnectionConfirm() {
      this.loading = true;
      try {
        this.pendingDisconnections = await this.$agendaCaldavService.countConnectedUsers(this.server.id);
      } catch (e) {
        // Without the count the administrator cannot be told what the change
        // costs: nothing is stored.
        this.$root.$emit('alert-message', this.$t('caldav.admin.servers.drawer.disconnection.countFailed'), 'error');
        return true;
      } finally {
        this.loading = false;
      }
      if (this.pendingDisconnections) {
        this.$refs.disconnectionConfirm.open();
        return true;
      }
      return false;
    },
    /**
     * Creates or updates the drawer's server, then refreshes the table and
     * tells the agenda apps that the connectors changed. A server whose
     * administrator chose neither a font icon nor an image is saved with
     * none: its identity is then the packaged calendar glyph everywhere, as
     * `serverIconIdentity.js` resolves it, and a plain rename can never
     * silently persist a glyph the administrator never picked.
     *
     * @param {Boolean} confirmed true only from the disconnection confirmation's OK
     * @returns {Promise} resolves once saved and announced
     */
    async saveServer(confirmed) {
      // Only the confirmation's OK passes a provider change: the Save button hands in
      // its click event, and a dialog dismissed any other way leaves nothing behind.
      if (confirmed !== true && this.changesProvider() && await this.holdsForDisconnectionConfirm()) {
        return;
      }
      this.pendingDisconnections = 0;
      this.loading = true;
      this.applyTicks();
      const isNew = !this.server.id;
      // What the sweep observed is not an administrator's input and the server
      // keeps its own record of it, so it is not sent back: a payload carrying
      // it would be asking the registry to accept the evidence it produced.
      const payload = {...this.server};
      delete payload.observedQuirks;
      // Always a real value, on every save. See mirrorTargets.mirrorTargetOf:
      // the storage's tolerance for an absent destination protected rows only
      // while this drawer had nothing to say about it, and a save that left it
      // out now would be relying on a guard that no longer guards anything.
      payload.mirrorTarget = mirrorTargetOf(this.server.mirrorTarget);
      // Same rule for the door, sharpened: where the radio is offered the save
      // states the form's value; everywhere else it states CalDAV explicitly -
      // an omitted key would keep a stale stored channel (EXO-90307).
      payload.writeChannel = writeChannelToSave(this.server);
      // Relayed as typed. The keys belong to the provider's descriptor, and the
      // server validates them against it before anything is written.
      payload.providerConfig = this.providerConfig;
      try {
        if (isNew) {
          await this.$agendaCaldavService.createCaldavServer(payload);
        } else {
          await this.$agendaCaldavService.updateCaldavServer(payload);
        }
        if (isNew) {
          this.$root.$emit('alert-message', this.$t('caldav.admin.servers.drawer.add.success'), 'success');
        } else {
          this.$root.$emit('alert-message', this.$t('caldav.admin.servers.drawer.edit.success'), 'success');
        }
        this.$root.$emit('refresh-caldav-servers-list');
        document.dispatchEvent(new CustomEvent('agenda-connectors-refresh'));
        this.close();
      } catch (e) {
        // A refusal comes back as a message code: the provider's own bundle
        // translates a refused configuration (connector.credentials.*), and this
        // add-on's bundle a refused registration or a managed row that may not move
        // to a provider asking the user. A translatable code beats the generic
        // "error", which tells the administrator nothing about a form they can
        // correct; a code no bundle carries keeps the generic message.
        if (e && e.messageCode && (e.messageCode.startsWith('connector.credentials.') || this.$te(e.messageCode))) {
          this.$root.$emit('alert-message', this.$t(e.messageCode), 'error');
        } else if (isNew) {
          this.$root.$emit('alert-message', this.$t('caldav.admin.servers.drawer.add.error'), 'error');
        } else {
          this.$root.$emit('alert-message', this.$t('caldav.admin.servers.drawer.edit.error'), 'error');
        }
      } finally {
        this.loading = false;
      }
    }
  }
};
</script>
