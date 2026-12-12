/**
 * OpalDesk Background Companion Hub, Call Control HUD Coordinator, T9 Dialer & BLE Nearby Controller.
 *
 * Transport arbitration:
 *  - When an active Desktop Cast session is authenticated, all Companion events/actions flow over
 *    the active Cast socket (zero duplicate connections).
 *  - When Desktop Cast is idle, CompanionController maintains a lightweight `SESSION_ROLE_COMPANION`
 *    control-only WebSocket (no video/audio) to keep notifications, media remote, Handoff,
 *    call HUD, file manager, and APK installer live in the background / system tray!
 */

import { formatEndpointAuthority } from './endpoint.js';
import { OpalFileBrowserClient } from './file_browser_client.js';
import { getSavedToken, saveDeviceRecord } from './cast_storage.js';
import { CompanionDevicePool } from './companion_device_pool.js';
import {
  TYPE_HELLO,
  TYPE_AUTH_RESULT,
  TYPE_DEVICE_STATE,
  TYPE_CLIPBOARD_PUSH,
  TYPE_INPUT_TEXT,
  TEXT_MODE_SET_CLIPBOARD_ONLY,
  TEXT_MODE_AUTO_CLIPBOARD_ONLY,
  FLAG_CLIPBOARD_IMAGE_PNG,
  TYPE_NOTIFICATION_EVENT,
  TYPE_MEDIA_STATE,
  TYPE_CALL_STATE,
  TYPE_NOTIFICATION_ACTION,
  TYPE_MEDIA_ACTION,
  TYPE_CALL_ACTION,
  TYPE_PING,
  TYPE_PONG,
  SESSION_ROLE_COMPANION,
  encodeFrame,
  decodeFrame,
  encodeHello,
  decodeAuthResult,
  decodeDeviceState,
  decodeClipboardPush,
  encodeTextEvent,
  encodeImageClipboardEvent,
  decodeNotificationEvent,
  decodeMediaState,
  decodeCallState,
  encodeNotificationAction,
  encodeMediaAction,
  encodeCallAction,
  encodePingPong,
} from './protocol.js';
import {
  createNotificationStore,
  sanitizeDialNumber,
  callSessionKey,
  shouldShowCallHud,
  resolveHandoffInfo,
} from './companion_core.js';
import { t } from './i18n.js';
import { configureDeviceFiles, refreshDeviceFileAccess, verifiedLobbyFileRoutes } from './device_lobby.js';
import { validClipboardPng, MAX_CLIPBOARD_PNG } from './clipboard_image.js';
import { decodeHostFileInvitation, validatedWebLink } from './host_file_invitation.js';
import { formatBytes } from './file_browser_client.js';
import { renderBleNearbyCard, renderNotificationsList } from './companion_notifications_view.js';
import {
  renderWebCallHud,
  refreshCallDurationTick,
  renderT9Keypad,
  renderCompanionCallBanner,
  renderCompanionMediaBox,
} from './companion_media_hud.js';

const $ = (id) => document.getElementById(id);

const NOTIF_BURST_WINDOW_MS = 1500;
const NOTIF_BURST_MAX = 3;

export class OpalCompanionController {
  constructor(app) {
    this.app = app;
    this.desktop = app.desktop;

    this.castNotifications = createNotificationStore();
    this.notificationRouteSequence = 0;
    this.castNotificationRoute = ++this.notificationRouteSequence;
    this.mediaState = null;
    this.callState = null;
    this.handoff = null;
    this.peerDeviceState = null;
    this.dismissedCallKey = '';
    this.callTimer = null;

    this.pool = new CompanionDevicePool();
    // Device details must use an authenticated route for that exact device,
    // independently of the background hub's current selection.
    configureDeviceFiles(() => verifiedLobbyFileRoutes(this.pool.list(), this.fileRoutes()), async route => {
      if (await this.app.fileBrowser.openNativeDeviceWindow(route)) return;
      if (route.isOnline()) this.app.fileBrowser.openDeviceWindow('files', route);
      else this.app.showToast(t('fm.needConnectToast'));
    });
    this.clipboardSequence = 1;
    this.autoConnectAttempted = false;
    this.recentNativeNotifTimes = [];

    // BLE Nearby devices
    this.bleSupported = false;
    this.bleDevices = [];
    this.bleNote = '';
    this.bleBusyAddress = '';
  }

  renderScopedDeviceTools() {
    const body = $('companionBody');
    if (!body) return;
    let list = $('companionScopedDeviceTools');
    if (!list) { list = document.createElement('div'); list.id = 'companionScopedDeviceTools'; body.prepend(list); }
    const rows = [];
    for (const entry of this.pool.list()) {
      if (!this.isOnline(entry)) continue;
      const generation = entry.generation;
      const live = () => this.pool.contains(entry) && this.isOnline(entry) && entry.generation === generation;
      const row = document.createElement('div'); row.className = 'companion-notif-item';
      const title = document.createElement('div'); title.textContent = entry.target.deviceName || entry.target.host; row.append(title);
      const status = entry.scopedStatus;
      if (status && Number.isInteger(status.chargingState)) {
        const text = document.createElement('div');
        const parts = [Number.isInteger(status.batteryPct) && status.batteryPct >= 0 && status.batteryPct <= 100 ? `${status.batteryPct}%` : '—'];
        if (status.chargingState === 1) parts.push(t('companion.deviceCharging'));
        if (['wifi','ethernet','cellular','vpn','other'].includes(status.networkType)) parts.push(status.networkType);
        if (Number.isSafeInteger(status.storageFreeBytes) && Number.isSafeInteger(status.storageTotalBytes) && status.storageFreeBytes >= 0 && status.storageTotalBytes >= status.storageFreeBytes)
          parts.push(`${formatBytes(status.storageFreeBytes)} / ${formatBytes(status.storageTotalBytes)}`);
        text.textContent = parts.join(' · '); row.append(text);
      }
      const button = (label, action) => {
        const b = document.createElement('button'); b.type = 'button'; b.className = 'btn'; b.textContent = label;
        b.onclick = () => { if (live()) action(); }; row.append(b);
      };
      button(t('companion.refreshDeviceStatus'), () => {
        this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({op:'device_status'}));
        this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({op:'sync'}));
      });
      const media = entry.scopedMedia;
      if (media?.active) {
        const name = document.createElement('div'); name.textContent = media.title || media.appLabel; row.append(name);
        for (const [op,label] of [['previous','⏮'], [media.playing?'pause':'play',media.playing?'⏸':'▶'], ['next','⏭']]) {
          button(label, () => { if (entry.scopedMedia?.active) this.sendEntryFrame(entry, TYPE_MEDIA_ACTION, 0, encodeMediaAction({op})); });
        }
      }
      rows.push(row);
    }
    list.replaceChildren(...rows); list.hidden = !rows.length;
  }

  receiveHostOffer(entry, invitation) {
    if (!this.pool.contains(entry) || !this.isOnline(entry) || !entry.hostOffers ||
        entry.hostOffers.size >= 8 || entry.hostOffers.has(invitation.id)) return;
    const generation = entry.generation;
    const offer = { invitation, busy: false, timer: null, deadline: invitation.expiresAt, accepted: false };
    offer.expire = () => {
      if (entry.generation !== generation || entry.hostOffers?.get(invitation.id) !== offer) return;
      if (Date.now() < offer.deadline) { offer.timer = setTimeout(offer.expire, offer.deadline - Date.now()); return; }
      entry.hostOffers.delete(invitation.id); this.renderCompanionHub();
    };
    offer.timer = setTimeout(offer.expire, Math.max(0, offer.deadline - Date.now()));
    entry.hostOffers.set(invitation.id, offer);
    this.app.showToast(t('companion.shareIncoming', { name: invitation.name }));
    if (this.desktop.enabled && this._consumeNativeNotifBudget()) void this.desktop.sendNativeNotification({
      title: t('companion.shareIncoming', { name: invitation.name }), body: entry.target.deviceName || entry.target.host,
      tag: JSON.stringify([entry.notificationRoute, invitation.id]), appLabel: 'OpalCast' });
    this.renderCompanionHub();
  }

  findHostInvitation(row) {
    if (!row?.path?.startsWith('/__opal_offer__/')) return null;
    const id = row.path.slice('/__opal_offer__/'.length);
    for (const entry of this.pool.list()) {
      if (!this.isOnline(entry) || entry.target.certFingerprint?.toLowerCase() !== row.fingerprint) continue;
      const offer = entry.hostOffers?.get(id);
      if (offer && !offer.busy && !offer.invitation.url && offer.invitation.size === row.total && Date.now() < offer.deadline)
        return { entry, offer };
    }
    return null;
  }

  async actOnHostOffer(entry, offer, accept) {
    const generation = entry.generation, client = entry.fileClient, invitation = offer.invitation;
    const live = () => this.pool.contains(entry) && this.isOnline(entry) && entry.generation === generation &&
      entry.fileClient === client && entry.hostOffers?.get(invitation.id) === offer && Date.now() < offer.deadline;
    if (!live() || offer.busy) return;
    if (accept) {
      if (!invitation.url && !offer.accepted) {
        offer.accepted = true; offer.deadline = Date.now() + 30 * 60_000;
        clearTimeout(offer.timer); offer.timer = setTimeout(offer.expire, 30 * 60_000);
      }
      offer.busy = true; this.renderCompanionHub();
      try {
        if (invitation.url) {
          if (this.desktop.enabled) await this.desktop.invoke('open_shared_web_link', { url: invitation.url });
          else { const link = document.createElement('a'); link.href = invitation.url; link.target = '_blank'; link.rel = 'noopener noreferrer'; link.click(); }
        } else await this.app.fileBrowser.receiveHostInvitation({ client, fingerprint: entry.target.certFingerprint,
          name: entry.target.deviceName || entry.target.host, isOnline: live }, invitation);
      } catch (error) {
        this.app.showToast(error?.message || t('fm.downloadFail', { name: invitation.name }));
        offer.busy = false; this.renderCompanionHub(); return;
      }
    }
    if (live()) {
      this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: accept ? 'share_done' : 'share_reject', key: invitation.id }));
      clearTimeout(offer.timer); entry.hostOffers.delete(invitation.id);
    }
    this.renderCompanionHub();
  }

  renderHostOffers() {
    const body = $('companionBody');
    if (!body) return;
    let list = $('companionHostOffers');
    if (!list) { list = document.createElement('div'); list.id = 'companionHostOffers'; body.prepend(list); }
    const rows = [];
    for (const entry of this.pool.list()) {
      if (!this.isOnline(entry)) continue;
      for (const offer of entry.hostOffers?.values() || []) {
        if (Date.now() >= offer.deadline) continue;
        const row = document.createElement('div'); row.className = 'companion-notif-item';
        const label = document.createElement('div');
        label.textContent = `${entry.target.deviceName || entry.target.host} · ${offer.invitation.url || (offer.invitation.name + ' · ' + formatBytes(offer.invitation.size))}`;
        row.append(label);
        for (const accept of [true, false]) {
          const button = document.createElement('button'); button.type = 'button'; button.className = 'btn';
          button.textContent = t(accept ? (offer.invitation.url ? 'companion.openLink' : 'companion.shareAccept') : 'companion.shareReject'); button.disabled = offer.busy;
          button.onclick = () => void this.actOnHostOffer(entry, offer, accept); row.append(button);
        }
        rows.push(row);
      }
    }
    list.replaceChildren(...rows); list.hidden = rows.length === 0;
  }

  get selectedEntry() { return this.pool.selected; }
  get notifications() {
    return this.app.authenticated ? this.castNotifications :
      this.selectedEntry?.notifications || this.castNotifications;
  }
  notificationSources() {
    const sources = [];
    const seen = new Set();
    if (this.app.authenticated) {
      const fp = String(this.app.authenticatedDeviceFingerprint || '').toLowerCase();
      if (fp) seen.add(fp);
      sources.push({ id: this.castNotificationRoute, store: this.castNotifications,
        label: this.activePeerName, owner: true,
        send: payload => this.app.authenticated && this.app.sendOpalFrame(TYPE_NOTIFICATION_ACTION, 0, payload) });
    }
    for (const entry of this.pool.list()) {
      if (!this.isOnline(entry) || !entry.notifications) continue;
      const fp = String(entry.target.certFingerprint || '').toLowerCase();
      if (fp && seen.has(fp)) continue;
      if (fp) seen.add(fp);
      sources.push({ id: entry.notificationRoute, store: entry.notifications,
        label: entry.target.deviceName || entry.target.host,
        owner: !this.app.authenticated && entry === this.selectedEntry,
        send: payload => this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, payload) });
    }
    return sources;
  }
  aggregateNotifications() {
    return this.notificationSources().flatMap(source => source.store.getItems().map(item => ({
      ...item, key: JSON.stringify([source.id, item.key]), sourceLabel: source.label, canPopout: source.owner,
    }))).sort((a, b) => b.postTimeMs - a.postTimeMs || a.key.localeCompare(b.key)).slice(0, 120);
  }
  notificationRoute(key) {
    try {
      const [id, originalKey] = JSON.parse(key);
      const source = this.notificationSources().find(s => s.id === id);
      if (!source || !source.store.getItems().some(item => item.key === originalKey)) return null;
      return { source, originalKey };
    } catch { return null; }
  }
  sendNotificationForKey(key, op, extra = {}) {
    const route = this.notificationRoute(key);
    if (!route) return false;
    const sent = route.source.send(encodeNotificationAction({ op, key: route.originalKey, ...extra }));
    if (sent !== false && op === 'dismiss') route.source.store.dismissLocal(route.originalKey);
    this.renderCompanionHub();
    this._syncTrayStatus();
    return sent !== false;
  }
  get ws() { return this.selectedEntry?.ws || null; }
  get target() { return this.selectedEntry?.target || null; }
  get isCompanionOnline() { return this.isOnline(this.selectedEntry); }
  isOnline(entry) {
    return Boolean(entry?.authenticated && entry.ws?.readyState === WebSocket.OPEN);
  }

  sendEntryFrame(entry, type, flags = 0, payload = null) {
    if (!this.pool.contains(entry) || !this.isOnline(entry)) return false;
    try {
      entry.ws.send(encodeFrame(type, flags, undefined, payload || new Uint8Array(0)));
      return true;
    } catch { return false; }
  }

  getFileRoute(preferCompanion = false) {
    const entry = this.selectedEntry;
    if (preferCompanion && entry && !this.isOnline(entry)) return null;
    if ((preferCompanion || !this.app.authenticated) && this.isOnline(entry)) {
      const client = entry.fileClient;
      return { client, name: entry.target.deviceName || entry.target.host,
        fingerprint: entry.target.certFingerprint || '',
        isOnline: () => this.pool.contains(entry) && this.isOnline(entry) && entry.fileClient === client };
    }
    const socket = this.app.ws;
    if (this.app.authenticated && socket?.readyState === WebSocket.OPEN) {
      return { client: this.app.fileBrowserClient, name: $('stagePeerName')?.textContent || this.app.activeHost,
        fingerprint: this.app.authenticatedDeviceFingerprint || '',
        isOnline: () => this.app.ws === socket && this.app.authenticated && socket.readyState === WebSocket.OPEN };
    }
    return null;
  }

  async openCompanionFile(tab) {
    const route = this.getFileRoute(true);
    if (!route) { this.app.showToast(t('fm.needConnectToast')); return; }
    if (tab === 'files' && await this.app.fileBrowser.openNativeDeviceWindow(route)) return;
    this.app.fileBrowser.openDeviceWindow(tab, route);
  }

  fileRoutes() {
    const routes = this.pool.list().filter(entry => this.isOnline(entry)).map(entry => {
      const client = entry.fileClient;
      return { client, name: entry.target.deviceName || entry.target.host,
        fingerprint: entry.target.certFingerprint || '',
        isOnline: () => this.pool.contains(entry) && this.isOnline(entry) && entry.fileClient === client };
    });
    if (this.app.authenticated) {
      const cast = this.getFileRoute(false);
      if (cast) routes.push(cast);
    }
    return routes;
  }

  selectDevice(key) {
    if (!this.pool.select(key)) return;
    if (!this.app.authenticated) {
      this.clearCompanionState();
      this.sendEntryFrame(this.selectedEntry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'sync' }));
    }
    this.renderCompanionHub();
    this._syncTrayStatus();
  }

  onCastOwnerChanged() {
    this.castNotifications.clearAll();
    this.castNotificationRoute = ++this.notificationRouteSequence;
    this.clearCompanionState();
    if (!this.app.authenticated) {
      this.sendEntryFrame(this.selectedEntry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'sync' }));
    }
    this.renderCompanionHub();
    this._syncTrayStatus();
  }

  get activePeerName() {
    if (this.app.authenticated) {
      return $('stagePeerName')?.textContent || this.app.activeHost || 'Android';
    }
    return this.target?.deviceName || this.target?.host || '';
  }

  bindEvents() {
    $('companionClipboardBtn')?.addEventListener('click', () => this.openScopedClipboard());
    $('companionConnectBtn')?.addEventListener('click', () => void this.connectFromLobbyInput());
    $('companionDisconnectBtn')?.addEventListener('click', () => this.disconnect(t('companion.disconnectedToast')));
    $('companionDeviceSelect')?.addEventListener('change', (ev) => this.selectDevice(ev.target.value));
    $('companionFilesBtn')?.addEventListener('click', () => this.openCompanionFile('files'));
    $('companionStorageBtn')?.addEventListener('click', () => this.openCompanionFile('storage'));
    $('companionApkBtn')?.addEventListener('click', () => this.openCompanionFile('apk'));
    $('companionDialerBtn')?.addEventListener('click', () => this.openDialerModal());
    $('companionClearNotifsBtn')?.addEventListener('click', () => this.clearAllNotifications());
    $('companionHandoffPopoutBtn')?.addEventListener('click', () => {
      if (this.handoff?.pkg) {
        this.app.launchPopoutByPackage(this.handoff.pkg, this.handoff.label || this.handoff.pkg);
      }
    });

    // Media controls
    $('companionMediaPrevBtn')?.addEventListener('click', () => this.sendMediaAction('previous'));
    $('companionMediaPlayBtn')?.addEventListener('click', () => this.sendMediaAction('toggle'));
    $('companionMediaNextBtn')?.addEventListener('click', () => this.sendMediaAction('next'));

    // OTP copy
    $('companionOtpCopyBtn')?.addEventListener('click', () => {
      const otp = this.notifications.getLatestOtp();
      if (otp?.code) this.app.copyText(otp.code, t('companion.otpCopiedToast', { code: otp.code }));
    });

    // T9 Quick Dialer modal
    $('closeDialerModalBtn')?.addEventListener('click', () => this.closeDialerModal());
    $('dialerModalOverlay')?.addEventListener('click', (e) => {
      if (e.target === $('dialerModalOverlay')) this.closeDialerModal();
    });
    $('dialerNumberInput')?.addEventListener('input', (e) => {
      e.target.value = sanitizeDialNumber(e.target.value);
    });
    $('dialerBackspaceBtn')?.addEventListener('click', () => {
      const inp = $('dialerNumberInput');
      if (!inp) return;
      inp.value = inp.value.slice(0, -1);
      inp.focus();
    });
    $('dialerCallBtn')?.addEventListener('click', () => this.submitDialerCall());
    $('dialerNumberInput')?.addEventListener('keydown', (e) => {
      if (e.key === 'Enter') {
        e.preventDefault();
        this.submitDialerCall();
      }
    });
    renderT9Keypad();

    // Web fallback floating Call HUD actions
    $('webCallHudAnswerBtn')?.addEventListener('click', () => this.handleCallHudAction({ op: 'answer' }));
    $('webCallHudRejectBtn')?.addEventListener('click', () => this.handleCallHudAction({ op: 'reject' }));
    $('webCallHudMuteBtn')?.addEventListener('click', () => this.handleCallHudAction({ op: 'toggle_mute' }));
    $('webCallHudSpeakerBtn')?.addEventListener('click', () => this.handleCallHudAction({ op: 'toggle_speaker' }));
    $('webCallHudHangupBtn')?.addEventListener('click', () => this.handleCallHudAction({ op: 'hangup' }));
    $('webCallHudDismissBtn')?.addEventListener('click', () => this.handleCallHudAction({ op: 'dismiss_hud' }));

    // BLE Nearby refresh
    $('refreshBleBtn')?.addEventListener('click', () => void this.refreshBleNearby(true));

    // Tauri desktop event listeners (main window only: Call HUD actions + deep links + tray commands)
    if (this.desktop.enabled && this.app.sessionRole !== 'standalone_app') {
      this.desktop.listenEvent('opaldesk:call-hud-action', (payload) => {
        if (payload && typeof payload === 'object') {
          this.handleCallHudAction(payload);
        }
      });
      this.desktop.listenEvent('opaldesk:tray-action', (payload) => {
        const action = String(payload?.action || '');
        if (action === 'open_files') this.app.fileBrowser.open('files');
        else if (action === 'open_storage') this.app.fileBrowser.open('storage');
        else if (action === 'open_dialer') this.openDialerModal();
        else if (action === 'connect_companion') void this.tryAutoConnectCompanion(true);
      });
      this.desktop.listenEvent('opaldesk:deep-link', (payload) => {
        if (payload?.url) {
          this.handleDeepLinkUrl(String(payload.url));
        }
      });
    }
  }

  async initialize() {
    if (this.app.sessionRole === 'standalone_app') return;
    this.renderCompanionHub();
    if (this.desktop.enabled) {
      void this.refreshBleNearby(false);
      // Register zero-admin HKCU opaldesk:// protocol silently on first start
      void this.desktop.registerUrlProtocol().catch(() => {});
      // Auto-connect companion in background if enabled and trusted device is reachable via mDNS
      const prefs = this.desktop.clientPrefs;
      if (prefs?.companionAutoConnect !== false) {
        setTimeout(() => void this.tryAutoConnectCompanion(false), 1800);
      }
    }
  }

  /**
   * Sends a control frame using the active Desktop Cast socket first, or falls back to
   * the lightweight Background Companion socket. Returns true if dispatched.
   */
  sendControlFrame(type, flags = 0, payload = null) {
    if (this.app.authenticated && this.app.ws && this.app.ws.readyState === WebSocket.OPEN) {
      return this.app.sendOpalFrame(type, flags, payload || new Uint8Array(0));
    }
    if (this.isCompanionOnline) {
      try {
        this.ws.send(encodeFrame(type, flags, undefined, payload || new Uint8Array(0)));
        return true;
      } catch {
        return false;
      }
    }
    return false;
  }

  getControlBufferedAmount() {
    if (this.app.authenticated && this.app.ws && this.app.ws.readyState === WebSocket.OPEN) {
      return Number(this.app.ws.bufferedAmount || 0);
    }
    if (this.isCompanionOnline && this.ws) {
      return Number(this.ws.bufferedAmount || 0);
    }
    return 0;
  }

  hasControlChannel() {
    return Boolean(
      (this.app.authenticated && this.app.ws?.readyState === WebSocket.OPEN) ||
      this.isCompanionOnline
    );
  }

  // ==================== COMPANION BACKGROUND SESSION ====================

  async tryAutoConnectCompanion(manual = false) {
    if (!manual && this.autoConnectAttempted) return;
    this.autoConnectAttempted = true;
    const mdns = this.desktop.mdnsDevices || [];
    const trusted = this.desktop.trustedDevices || [];
    let found = false;
    for (const dev of mdns) {
      const match = trusted.find((item) => item.authToken &&
        ((item.host === dev.host && Number(item.port) === Number(dev.port || 19878)) ||
         (dev.fingerprintPrefix && item.certFingerprint?.startsWith(dev.fingerprintPrefix))));
      if (!match) continue;
      found = true;
      await this.connectTarget({
        host: dev.host, port: dev.port || 19878, transport: 'wifi',
        deviceName: dev.displayName || match.displayName || dev.host,
        certFingerprint: match.certFingerprint || '',
      }, { silent: !manual, select: false });
    }
    if (manual && !found && trusted[0]) {
      await this.connectTarget({
        host: trusted[0].host, port: trusted[0].port || 19878, transport: 'wifi',
        deviceName: trusted[0].displayName || trusted[0].host,
        certFingerprint: trusted[0].certFingerprint || '',
      });
    }
  }

  async connectFromLobbyInput() {
    if (this.app.transportMode === 'usb') {
      const serial = this.app.selectedAdbSerial || this.desktop.adbDevices.find((d) => d.state === 'device')?.serial || '';
      if (!serial && this.desktop.enabled) {
        this.app.showToast(t('companion.errNoUsb'));
        return;
      }
      await this.connectTarget({
        host: '127.0.0.1',
        port: Number($('castPortInput')?.value) || 19878,
        transport: 'usb',
        adbSerial: serial,
        deviceName: serial || 'USB Android',
      });
      return;
    }
    const host = ($('castHostInput')?.value || '').trim();
    const port = Number($('castPortInput')?.value) || 19878;
    if (!host) {
      this.app.showToast(t('companion.errNeedHost'));
      return;
    }
    await this.connectTarget({ host, port, transport: 'wifi', deviceName: host });
  }

  async connectTarget(target, { silent = false, select = true } = {}) {
    const entry = this.pool.ensure(target);
    if (!entry) return;
    if (select || !this.selectedEntry) this.selectDevice(entry.key);
    if (entry.connecting || this.isOnline(entry)) return;
    // Only update an offline endpoint. Do not mutate the transport lease of
    // a connection that still owns pending operations.
    if (!this.pool.retargetOffline(entry, target)) return;
    target = { ...entry.target };
    clearTimeout(entry.retryTimer);
    entry.retryTimer = null;
    entry.connecting = true;
    entry.state = 'connecting';
    const generation = ++entry.generation;
    entry.lobbyVerifiedFingerprint = ''; // Presentation identity never survives a reconnect.
    const current = () => this.pool.contains(entry) && entry.generation === generation;
    this.renderCompanionHub();
    try {
      let wsUrl = '';
      const isUsb = target.transport === 'usb';
      if (this.desktop.enabled) {
        if (isUsb) {
          const fwd = await this.desktop.bootstrapAndForwardUsb(target.adbSerial || '');
          if (!current()) return;
          entry.target.port = fwd.localPort;
          wsUrl = fwd.localWsUrl;
        } else {
          const tunnel = await this.app.ensureDesktopTlsTunnel(
            target.host, target.port || 19878, '/ws', entry.target.certFingerprint || ''
          );
          if (!current()) return;
          if (!tunnel) { this.closeEntry(entry, 'failed'); return; }
          entry.target.certFingerprint = tunnel.verifiedFingerprint;
          entry.lobbyVerifiedFingerprint = tunnel.verifiedFingerprint;
          wsUrl = tunnel.localWsUrl;
        }
      } else {
        wsUrl = isUsb ? `ws://127.0.0.1:${target.port || 19878}/ws`
          : `wss://${formatEndpointAuthority(target.host, target.port || 19878)}/ws`;
      }
      const authToken = isUsb ? '' :
        ((this.desktop.enabled && this.desktop.getTrustedToken(target.host, target.port || 19878)) ||
          getSavedToken(target.host, target.port || 19878));
      if (!current()) return;
      const ws = new WebSocket(wsUrl);
      ws.binaryType = 'arraybuffer';
      entry.ws = ws;
      const ownsSocket = () => current() && entry.ws === ws;
      entry.fileClient = new OpalFileBrowserClient({
        sendFrame: (type, flags, payload) => ownsSocket() && this.sendEntryFrame(entry, type, flags, payload),
        getBufferedAmount: () => ownsSocket() ? Number(ws.bufferedAmount || 0) : 0,
      });
      entry.handshakeTimer = setTimeout(() => {
        if (ownsSocket() && !entry.authenticated) this.closeEntry(entry, 'failed');
      }, 75_000);
      ws.onopen = () => {
        if (!ownsSocket()) return;
        const hello = encodeHello({
          clientName: this.desktop.enabled ? 'OpalCast Windows' : 'OpalCast Web',
          clientId: this.app.clientId, width: 720, height: 1280, dpi: 240, fps: 30,
          bitrateKbps: 2500, audioEnabled: false, authToken,
          transportHint: isUsb ? 'usb' : 'wifi_tls',
          clientPlatform: this.desktop.enabled ? 'windows' : 'web',
          sessionRole: SESSION_ROLE_COMPANION, companionEvents: true,
        });
        ws.send(encodeFrame(TYPE_HELLO, 0, undefined, hello));
      };
      ws.onmessage = (ev) => {
        if (!ownsSocket() || !(ev.data instanceof ArrayBuffer)) return;
        let frame;
        try { frame = decodeFrame(ev.data); } catch { return; }
        this.handleCompanionSocketFrame(frame, entry);
      };
      ws.onerror = () => {
        if (!ownsSocket()) return;
        if (!silent) this.app.showToast(t('companion.errConnectFailed'));
        this.closeEntry(entry, 'offline', { retry: true });
      };
      ws.onclose = () => {
        if (ownsSocket()) this.closeEntry(entry, 'offline', { retry: true });
      };
    } catch (err) {
      if (!current()) return;
      this.closeEntry(entry, 'failed', { retry: true });
      if (!silent) this.app.showToast(t('companion.errConnectDetail', { error: err?.message || err }));
    }
  }

  closeEntry(entry, state = 'offline', { remove = false, retry = false } = {}) {
    if (!this.pool.contains(entry)) return;
    ++entry.generation;
    clearInterval(entry.pingTimer);
    clearTimeout(entry.handshakeTimer);
    clearTimeout(entry.retryTimer);
    entry.pingTimer = entry.handshakeTimer = entry.retryTimer = null;
    const ws = entry.ws;
    entry.ws = null;
    entry.authenticated = entry.connecting = false;
    entry.notifications?.clearAll();
    entry.scopedClipboard = null;
    entry.notificationRoute = null;
    entry.scopedStatus = null; entry.scopedMedia = null;
    for (const offer of entry.hostOffers?.values() || []) clearTimeout(offer.timer);
    entry.hostOffers?.clear();
    entry.state = state;
    if (ws) {
      ws.onopen = ws.onmessage = ws.onerror = ws.onclose = null;
      try { ws.close(); } catch {}
    }
    entry.fileClient?.reset(t('companion.resetDisconnected'));
    if (entry.fileClient && this.app.fileBrowser?.client === entry.fileClient) this.app.fileBrowser.clearSessionCaches?.();
    const wasSelected = entry === this.selectedEntry;
    if (remove) this.pool.remove(entry);
    if (wasSelected && !this.app.authenticated) {
      this.clearCompanionState();
      if (remove) this.sendEntryFrame(this.selectedEntry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'sync' }));
    }
    if (!remove && retry && entry.retryAllowed &&
        this.desktop.clientPrefs?.companionAutoConnect !== false) {
      const delay = Math.min(60_000, 5000 * (2 ** Math.min(entry.retryCount++, 4)));
      entry.retryTimer = setTimeout(() => {
        if (this.pool.contains(entry) && !entry.connecting) {
          void this.connectTarget(entry.target, { silent: true, select: false });
        }
      }, delay);
    }
    this.renderCompanionHub();
    this._syncTrayStatus();
  }

  disconnect(toastMsg = '', { quiet = false } = {}) {
    if (this.selectedEntry) this.closeEntry(this.selectedEntry, 'offline', { remove: true });
    if (toastMsg && !quiet) this.app.showToast(toastMsg);
  }

  handleCompanionSocketFrame(frame, entry) {
    if (!this.pool.contains(entry)) return;
    if (frame.type === TYPE_AUTH_RESULT) {
      const auth = decodeAuthResult(frame.payload);
      const expected = String(entry.target.certFingerprint || '').toLowerCase();
      const reported = String(auth.certFingerprint || '').toLowerCase();
      if (!auth.ok || (expected && reported && expected !== reported)) {
        entry.retryAllowed = false;
        this.closeEntry(entry, 'failed');
        this.app.showToast(auth.ok ? t('cast.errInvalidCert') : (auth.message || t('companion.errRejected')));
        return;
      }
      if (entry.authenticated) return;
      const identity = reported || expected;
      if (identity) {
        const resolved = this.pool.resolveAuthenticatedIdentity(entry, identity);
        if (!resolved) {
          entry.retryAllowed = false;
          this.closeEntry(entry, 'failed');
          return;
        }
        if (resolved.redundant.includes(this.selectedEntry)) this.selectDevice(resolved.owner.key);
        for (const redundant of resolved.redundant) this.closeEntry(redundant, 'offline', { remove: true });
        if (resolved.owner !== entry) return;
      }
      clearTimeout(entry.handshakeTimer);
      entry.handshakeTimer = null;
      entry.authenticated = true;
      entry.notifications = createNotificationStore();
      entry.scopedClipboard = null;
      entry.notificationRoute = ++this.notificationRouteSequence;
      entry.hostOffers = new Map();
      entry.scopedStatus = null; entry.scopedMedia = null;
      entry.connecting = false;
      entry.state = 'online';
      entry.retryCount = 0;
      if (auth.deviceName) entry.target.deviceName = auth.deviceName;
      if (reported) entry.target.certFingerprint = reported;
      if (entry.target.transport !== 'usb') {
        const { host, port, deviceName, certFingerprint } = entry.target;
        const token = auth.authToken ||
          (this.desktop.enabled && this.desktop.getTrustedToken(host, port)) || getSavedToken(host, port);
        if (token) {
          entry.retryAllowed = true;
          saveDeviceRecord({ host, port, deviceName, authToken: token, permanent: Boolean(auth.permanent) });
        }
        if (auth.authToken && this.desktop.enabled && certFingerprint) {
          this.desktop.upsertTrustedDevice({
            host, port, displayName: deviceName || host, model: '',
            certFingerprint, authToken: auth.authToken, permanent: Boolean(auth.permanent),
            lastConnectedAtMs: Date.now(),
          }).catch(() => {});
        }
      }
      this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'sync' }));
      this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'share_ready' }));
      this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'device_status' }));
      clearInterval(entry.pingTimer);
      entry.pingTimer = setInterval(() => this.sendEntryFrame(entry, TYPE_PING, 0, encodePingPong(entry.pingSeq++)), 12_000);
      this.renderCompanionHub();
      this._syncTrayStatus();
      return;
    }
    if (!entry.authenticated) return;
    if (entry.fileClient?.handleFrame(frame)) return;
    if (frame.type === TYPE_NOTIFICATION_EVENT) {
      // Control acknowledgements are never added to the notification timeline.
      if (frame.payload.byteLength <= 4096) {
        try {
          const event = JSON.parse(new TextDecoder().decode(frame.payload));
          if (event?.action === 'clipboard_subscription') {
            if (event.key === entry.clipboardSubscriptionKey) entry.clipboardAutoGranted = event.active === true;
            return;
          }
        } catch {}
      }
      const offer = decodeHostFileInvitation(frame.payload);
      if (offer) { this.receiveHostOffer(entry, offer); return; }
      // Avoid duplicate copies from the currently casting device.
      const duplicate = this.app.authenticated && this.app.authenticatedDeviceFingerprint &&
        this.app.authenticatedDeviceFingerprint === entry.target.certFingerprint;
      this.handleNotificationFrame(frame.payload, entry, !duplicate);
      return;
    }
    if (frame.type === TYPE_CLIPBOARD_PUSH) {
      try {
        const clip = decodeClipboardPush(frame.payload, frame.flags);
        const revision = (entry.clipboardRevision || 0) + 1;
        entry.clipboardRevision = revision;
        // Retain only the latest bounded text value per connection; no
        // background socket can automatically write the system clipboard.
        if (!clip.isImage && typeof clip.text === 'string' && clip.text.length <= 256 * 1024) {
          entry.scopedClipboard = { generation: entry.generation, revision, text: clip.text };
        } else if (clip.isImage && validClipboardPng(clip.pngData)) {
          entry.scopedClipboard = { generation: entry.generation, revision, png: clip.pngData.slice() };
        }
      } catch {}
      return;
    }
    // Management snapshots belong to their own companion connection, not the cast owner.
    if (frame.type === TYPE_DEVICE_STATE) {
      try { entry.scopedStatus = decodeDeviceState(frame.payload); } catch { return; }
      if (entry === this.selectedEntry && !this.app.authenticated) this.handleDeviceState(entry.scopedStatus);
      else this.renderCompanionHub();
      return;
    }
    if (frame.type === TYPE_MEDIA_STATE) {
      try { entry.scopedMedia = decodeMediaState(frame.payload); } catch { return; }
      if (entry === this.selectedEntry && !this.app.authenticated) this.handleMediaStateFrame(frame.payload);
      else this.renderCompanionHub();
      return;
    }
    // Calls retain one explicitly selected owner.
    if (entry !== this.selectedEntry || this.app.authenticated) return;
    switch (frame.type) {
      case TYPE_DEVICE_STATE: this.handleDeviceState(decodeDeviceState(frame.payload)); break;
      case TYPE_MEDIA_STATE: this.handleMediaStateFrame(frame.payload); break;
      case TYPE_CALL_STATE: this.handleCallStateFrame(frame.payload); break;
      case TYPE_PONG: break;
      default: break;
    }
  }

  scopedClipboardRoute(entry = this.selectedEntry) {
    if (!entry || !this.isOnline(entry)) return null;
    const generation = entry.generation;
    const valid = () => this.pool.contains(entry) && this.isOnline(entry) && entry.generation === generation;
    let subscriptionKey = null;
    return {
      name: entry.target.deviceName || entry.target.host,
      valid,
      revision: () => valid() ? entry.clipboardRevision || 0 : -1,
      subscribe: () => {
        if (!valid()) return false;
        entry.scopedClipboard = null;
        subscriptionKey = crypto.randomUUID(); entry.clipboardSubscriptionKey = subscriptionKey; entry.clipboardAutoGranted = null;
        return this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'clipboard_subscribe', key: subscriptionKey }));
      },
      granted: () => valid() && entry.clipboardSubscriptionKey === subscriptionKey ? entry.clipboardAutoGranted : false,
      unsubscribe: () => {
        if (!valid() || !subscriptionKey || entry.clipboardSubscriptionKey !== subscriptionKey) return false;
        const key = subscriptionKey; subscriptionKey = null; entry.clipboardSubscriptionKey = null; entry.clipboardAutoGranted = false;
        return this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'clipboard_unsubscribe', key }));
      },
      refresh: () => {
        if (!valid()) return false;
        entry.scopedClipboard = null;
        return this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'clipboard_sync' }));
      },
      openLink: raw => {
        const url = validatedWebLink(raw);
        return !!url && valid() && this.sendEntryFrame(entry, TYPE_NOTIFICATION_ACTION, 0, encodeNotificationAction({ op: 'share_open_link', replyText: url }));
      },
      read: () => valid() && entry.scopedClipboard?.generation === generation ? entry.scopedClipboard.text ?? null : null,
      readImage: () => valid() && entry.scopedClipboard?.generation === generation ? entry.scopedClipboard.png ?? null : null,
      sendImage: png => valid() && validClipboardPng(png) &&
        this.sendEntryFrame(entry, TYPE_INPUT_TEXT, FLAG_CLIPBOARD_IMAGE_PNG,
          encodeImageClipboardEvent(TEXT_MODE_SET_CLIPBOARD_ONLY, this.clipboardSequence++, png)),
      send: (text, automatic = false) => valid() && (!automatic || entry.clipboardSubscriptionKey === subscriptionKey && entry.clipboardAutoGranted === true) && typeof text === 'string' && !!text &&
        new TextEncoder().encode(text).length <= 256 * 1024 &&
        this.sendEntryFrame(entry, TYPE_INPUT_TEXT, 0,
          encodeTextEvent(automatic ? TEXT_MODE_AUTO_CLIPBOARD_ONLY : TEXT_MODE_SET_CLIPBOARD_ONLY, this.clipboardSequence++, text)),
    };
  }

  openScopedClipboard() {
    const route = this.scopedClipboardRoute();
    if (!route) { this.app.showToast(t('fm.notConnectedBanner')); return; }
    const dialog = $('companionClipboardDialog');
    if (!dialog) return;
    this.stopScopedClipboardAuto?.();
    $('companionClipboardName').textContent = route.name;
    const text = $('companionClipboardText');
    let auto = $('companionClipboardAuto');
    if (!auto) {
      auto = document.createElement('button'); auto.id = 'companionClipboardAuto'; auto.type = 'button'; auto.className = 'btn';
      $('companionClipboardSend').after(auto);
    }
    let timer = null, active = false, starting = false, polling = false, localSeen = null, remoteRevision = -1, epoch = 0;
    const canSync = () => active && dialog.open && route.valid() && !this.app.authenticated && document.hasFocus();
    const stop = () => {
      epoch++; starting = false;
      if (active) route.unsubscribe();
      active = false; clearInterval(timer); timer = null; auto.textContent = t('companion.autoClipboard');
      window.removeEventListener('blur', stop);
    };
    this.stopScopedClipboardAuto = stop;
    const readLocal = async () => {
      if (this.desktop?.enabled) return await this.desktop.invoke('read_clipboard_text');
      // Do not repeatedly show browser clipboard permission prompts.
      if (!navigator.clipboard?.readText || !navigator.permissions?.query) throw new Error('Clipboard permission unavailable');
      const permission = await navigator.permissions.query({name:'clipboard-read'});
      if (permission.state !== 'granted') throw new Error('Clipboard read permission required');
      return await navigator.clipboard.readText();
    };
    const poll = async () => {
      if (!canSync()) { stop(); return; }
      if (route.granted() === false) { stop(); return; }
      if (route.granted() !== true) return;
      if (polling) return; polling = true;
      const generation = epoch;
      try {
        const local = await readLocal();
        if (!canSync() || generation !== epoch || route.granted() !== true) return;
        const remote = route.read();
        const revision = route.revision();
        if (local && local !== localSeen) {
          if (route.send(local, true)) { localSeen = local; remoteRevision = revision; }
          return;
        }
        localSeen = local;
        if (revision !== remoteRevision) {
          remoteRevision = revision;
          if (!remote) return;
          if (remote !== local) {
            const written = this.desktop?.enabled ? await this.desktop.writeClipboardText(remote) : (await navigator.clipboard.writeText(remote), true);
            if (written && canSync() && generation === epoch) localSeen = remote;
          }
        }
      } catch { if (generation === epoch) { stop(); this.app.showToast(t('companion.autoClipboardUnavailable')); } }
      finally { polling = false; }
    };
    stop();
    auto.onclick = async () => {
      if (active || starting) { stop(); return; }
      if (this.app.authenticated || !route.valid() || !document.hasFocus()) return;
      starting = true;
      const generation = ++epoch;
      let initial;
      try { initial = await readLocal(); } catch {
        if (generation === epoch) { stop(); this.app.showToast(t('companion.autoClipboardUnavailable')); }
        return;
      }
      if (generation !== epoch) return;
      starting = false;
      if (!dialog.open || !route.valid() || this.app.authenticated || !document.hasFocus()) return;
      localSeen = initial; remoteRevision = route.revision();
      if (!route.subscribe()) return;
      active = true; auto.textContent = t('companion.stopAutoClipboard');
      window.addEventListener('blur', stop);
      timer = setInterval(() => void poll(), 1000);
    };
    let openLink = $('companionClipboardOpenLink');
    if (!openLink) {
      openLink = document.createElement('button'); openLink.id = 'companionClipboardOpenLink'; openLink.type = 'button'; openLink.className = 'btn';
      $('companionClipboardSend').after(openLink);
    }
    openLink.textContent = t('companion.openLinkOnHost');
    openLink.onclick = () => {
      const url = validatedWebLink(text.value.trim());
      if (!url || !route.valid()) { this.app.showToast(t('companion.invalidLink')); return; }
      if (window.confirm(`${route.name}\n${url}`) && route.openLink(url)) this.app.showToast(t('companion.clipboardSent'));
    };
    route.refresh();
    text.value = route.read() ?? '';
    $('companionClipboardReceive').onclick = () => {
      const value = route.read();
      if (value === null) { this.app.showToast(t('companion.clipboardEmpty')); return; }
      text.value = value;
      this.app.copyText(value, t('cast.clipboardCopiedToast'));
    };
    $('companionClipboardSend').onclick = () => {
      if (!route.send(text.value)) { this.app.showToast(t('companion.clipboardEmpty')); return; }
      this.app.showToast(t('companion.clipboardSent'));
    };
    $('companionClipboardReceiveImage').onclick = async () => {
      const png = route.readImage();
      if (!png) { this.app.showToast(t('companion.clipboardEmpty')); return; }
      try {
        if (this.desktop?.enabled && this.desktop.writeClipboardImagePng &&
            await this.desktop.writeClipboardImagePng(png)) return;
        if (!route.valid() || typeof ClipboardItem === 'undefined' || !navigator.clipboard?.write) throw new Error();
        await navigator.clipboard.write([new ClipboardItem({'image/png':new Blob([png],{type:'image/png'})})]);
      } catch { this.app.showToast(t('cast.clipboardImgUnsupportedToast')); }
    };
    const imageInput = $('companionClipboardImageInput');
    $('companionClipboardSendImage').onclick = () => { if (route.valid()) imageInput.click(); };
    imageInput.onchange = async () => {
      const file = imageInput.files?.[0];
      imageInput.value = '';
      try {
        if (!file || file.size > MAX_CLIPBOARD_PNG || !dialog.open || !route.valid()) throw new Error();
        const png = new Uint8Array(await file.arrayBuffer());
        if (!dialog.open || !route.sendImage(png)) throw new Error();
        this.app.showToast(t('companion.clipboardSent'));
      } catch { this.app.showToast(t('companion.clipboardImageInvalid')); }
    };
    $('companionClipboardClose').onclick = () => dialog.close();
    dialog.onclose = () => {
      stop(); auto.onclick = null;
      if (this.stopScopedClipboardAuto === stop) this.stopScopedClipboardAuto = null;
      text.value = '';
      $('companionClipboardReceive').onclick = null;
      $('companionClipboardSend').onclick = null;
      openLink.onclick = null;
      $('companionClipboardReceiveImage').onclick = null;
      $('companionClipboardSendImage').onclick = null;
      imageInput.onchange = null;
      imageInput.value = '';
    };
    this.app.input?.releaseAllInputs?.();
    if (!dialog.open) dialog.showModal();
  }

  _consumeNativeNotifBudget() {
    const now = Date.now();
    this.recentNativeNotifTimes = this.recentNativeNotifTimes.filter((ts) => (now - ts) < NOTIF_BURST_WINDOW_MS);
    if (this.recentNativeNotifTimes.length >= NOTIF_BURST_MAX) {
      return false;
    }
    this.recentNativeNotifTimes.push(now);
    return true;
  }

  // ==================== SHARED DOWNLINK HANDLERS (DESKTOP CAST + COMPANION) ====================

  handleDeviceState(state) {
    this.peerDeviceState = state;
    this.handoff = resolveHandoffInfo(state);
    this.renderCompanionHub();
  }

  handleNotificationFrame(payload, entry = null, deliverNative = true) {
    let evt;
    try {
      evt = decodeNotificationEvent(payload);
    } catch {
      return;
    }
    const store = entry ? entry.notifications : this.castNotifications;
    if (!store) return;
    const sourceName = entry ? (entry.target.deviceName || entry.target.host) : this.activePeerName;
    const sourceId = entry ? entry.notificationRoute : this.castNotificationRoute;
    const { added } = store.applyEvent(evt);
    if (deliverNative && evt.action === 'posted' && added.length > 0 && this.desktop.enabled && this.app.sessionRole !== 'standalone_app') {
      for (const item of added.slice(0, NOTIF_BURST_MAX)) {
        if (!this._consumeNativeNotifBudget()) break;
        void this.desktop.sendNativeNotification({
          title: item.title || item.appLabel || t('companion.nativeNotifTitle'),
          body: item.otpCode ? t('companion.nativeNotifOtpBody', { code: item.otpCode, text: item.text }) : item.text,
          appLabel: sourceName + ' · ' + (item.appLabel || item.pkg || 'OpalDesk'),
          tag: JSON.stringify([sourceId, item.key]),
        });
      }
    }
    this.renderCompanionHub();
    this._syncTrayStatus();
  }

  handleMediaStateFrame(payload) {
    try {
      this.mediaState = decodeMediaState(payload);
    } catch {
      return;
    }
    this.renderCompanionHub();
  }

  handleCallStateFrame(payload) {
    let state;
    try {
      state = decodeCallState(payload);
    } catch {
      return;
    }
    this.callState = state;
    if (!state.isActive) {
      this.dismissedCallKey = '';
      clearInterval(this.callTimer);
      this.callTimer = null;
    } else if (state.state === 'offhook' && !this.callTimer) {
      this.callTimer = setInterval(() => refreshCallDurationTick(this.callState), 1000);
    }
    this.syncCallHudDisplay();
    this.renderCompanionHub();
    this._syncTrayStatus();
  }

  clearCompanionState() {
    this.mediaState = null;
    this.callState = null;
    this.handoff = null;
    this.peerDeviceState = null;
    this.dismissedCallKey = '';
    clearInterval(this.callTimer);
    this.callTimer = null;
    this.syncCallHudDisplay();
  }

  // ==================== ACTIONS ====================

  sendMediaAction(op, positionMs = null) {
    this.sendControlFrame(TYPE_MEDIA_ACTION, 0, encodeMediaAction({ op, positionMs }));
  }

  dismissNotification(key) {
    this.sendNotificationForKey(key, 'dismiss');
  }

  clearAllNotifications() {
    // Clear only the explicitly displayed, live sources. No fallback route.
    for (const source of this.notificationSources()) {
      if (source.send(encodeNotificationAction({ op: 'clear_all' })) !== false) source.store.clearLocal();
    }
    this.renderCompanionHub();
    this._syncTrayStatus();
  }

  invokeNotificationAction(key, actionIndex) {
    if (this.sendNotificationForKey(key, 'invoke_action', { actionIndex })) {
      this.app.showToast(t('companion.notifActionTriggered'));
    }
  }

  replyToNotification(key, text) {
    const clean = String(text || '').trim();
    if (!clean) return;
    if (this.sendNotificationForKey(key, 'reply', { replyText: clean })) {
      this.app.showToast(t('companion.notifReplySent'));
    }
  }

  handleCallHudAction(action) {
    const op = String(action?.op || '');
    if (op === 'dismiss_hud') {
      this.dismissedCallKey = callSessionKey(this.callState);
      this.syncCallHudDisplay();
      return;
    }
    if (!op) return;
    this.sendControlFrame(
      TYPE_CALL_ACTION,
      0,
      encodeCallAction({ op, number: action.number || null, smsText: action.smsText || null })
    );
  }

  // ==================== CALL HUD DISPLAY ====================

  syncCallHudDisplay() {
    const show = shouldShowCallHud(this.callState, this.dismissedCallKey);
    if (this.desktop.enabled) {
      if (show) {
        void this.desktop.updateCallHudState(this.callState).catch(() => {});
      } else {
        void this.desktop.hideCallHud().catch(() => {});
      }
      if ($('webCallHud')) $('webCallHud').hidden = true;
      return;
    }
    renderWebCallHud(this.callState, show);
  }

  // ==================== T9 QUICK DIALER ====================

  openDialerModal() {
    if (!this.hasControlChannel()) {
      this.app.showToast(t('companion.dialerNeedConnect'));
      return;
    }
    if ($('dialerModalOverlay')) {
      $('dialerModalOverlay').hidden = false;
      $('dialerNumberInput')?.focus();
    }
  }

  closeDialerModal() {
    if ($('dialerModalOverlay')) $('dialerModalOverlay').hidden = true;
  }

  submitDialerCall() {
    const num = sanitizeDialNumber($('dialerNumberInput')?.value || '');
    if (!num) {
      this.app.showToast(t('companion.dialerNeedNumber'));
      return;
    }
    this.sendControlFrame(TYPE_CALL_ACTION, 0, encodeCallAction({ op: 'dial', number: num }));
    this.app.showToast(t('companion.dialerSentToast', { number: num }));
    this.closeDialerModal();
  }

  // ==================== BLE NEARBY & INSTANT HOTSPOT ====================

  async refreshBleNearby(showToast = false) {
    const card = $('bleNearbyCard');
    if (!this.desktop.enabled || !card) return;
    try {
      const res = await this.desktop.scanBleNearby();
      this.bleSupported = Boolean(res?.supported);
      this.bleDevices = Array.isArray(res?.devices) ? res.devices : [];
      this.bleNote = String(res?.note || '');
      this.renderBleNearbyCard();
      if (showToast) {
        this.app.showToast(
          this.bleDevices.length
            ? t('companion.bleFoundToast', { count: this.bleDevices.length })
            : (this.bleNote || t('companion.bleNotFoundToast'))
        );
      }
    } catch {
      this.renderBleNearbyCard();
    }
  }

  renderBleNearbyCard() {
    renderBleNearbyCard({
      desktopEnabled: this.desktop.enabled,
      bleSupported: this.bleSupported,
      bleDevices: this.bleDevices,
      bleNote: this.bleNote,
      bleBusyAddress: this.bleBusyAddress,
      trustedDevices: this.desktop.trustedDevices,
      onTriggerHotspot: (dev, trustedMatch) => void this.triggerHotspotForBleDevice(dev, trustedMatch),
    });
  }

  async triggerHotspotForBleDevice(bleDev, trustedDev) {
    this.bleBusyAddress = bleDev.address;
    this.renderBleNearbyCard();
    try {
      const res = await this.desktop.triggerBleHotspot({
        address: bleDev.address,
        certFingerprintPrefix: bleDev.certFingerprintPrefix,
        clientId: this.app.clientId,
        authToken: trustedDev.authToken,
      });
      this.app.showToast(res?.message || t('companion.bleWakeSentToast'));
    } catch (err) {
      this.app.showToast(t('companion.bleWakeFailToast', { error: err?.message || err }));
    } finally {
      this.bleBusyAddress = '';
      this.renderBleNearbyCard();
    }
  }

  // ==================== DEEP LINK HANDLER (opaldesk://) ====================

  handleDeepLinkUrl(rawUrl) {
    try {
      const u = new URL(rawUrl);
      if (u.protocol !== 'opaldesk:') return;
      const host = u.searchParams.get('host') || '';
      const port = Number(u.searchParams.get('port') || 19878);
      const pkg = u.searchParams.get('pkg') || '';
      const cls = u.searchParams.get('cls') || '';
      const label = u.searchParams.get('appLabel') || pkg;
      const userId = Math.max(0, Math.round(Number(u.searchParams.get('userId') || 0)));
      const profileType = u.searchParams.get('profileType') || '';
      const deviceKey = u.searchParams.get('deviceKey') || `${host}:${port}`;
      const deviceName = u.searchParams.get('deviceName') || host;
      const fp = u.searchParams.get('fp') || '';
      const transport = u.searchParams.get('transport') || 'wifi';
      if (pkg && (host || transport === 'usb')) {
        void this.app.standalone.requestLaunchStandaloneApp(
          { pkg, cls, label, userId, profileType },
          { host, port, transport, deviceKey, deviceName, certFingerprint: fp }
        );
      }
    } catch {
      // Ignore malformed deep links
    }
  }

  // ==================== LOBBY COMPANION HUB RENDERER ====================

  renderCompanionHub(overrideState = '') {
    refreshDeviceFileAccess();
    this.renderHostOffers();
    this.renderScopedDeviceTools();
    if (this.app.fileBrowser?.syncDeviceWindows) this.app.fileBrowser.syncDeviceWindows(this.fileRoutes());
    const card = $('companionHubCard');
    if (!card) return;
    const online = this.hasControlChannel();
    const connecting = overrideState === 'connecting' || Boolean(this.selectedEntry?.connecting);
    const selector = $('companionDeviceSelect');
    if (selector) {
      const entries = this.pool.list();
      selector.hidden = entries.length === 0;
      selector.replaceChildren(...entries.map(entry => {
        const option = document.createElement('option');
        option.value = entry.key;
        option.textContent = (entry.target.deviceName || entry.target.host) + ' · ' +
          t(entry.state === 'online' ? 'companion.deviceOnline' : entry.state === 'connecting' ?
            'companion.deviceConnecting' : 'companion.deviceOffline');
        return option;
      }));
      selector.value = this.selectedEntry?.key || '';
    }

    const statusPill = $('companionStatusPill');
    if (statusPill) {
      if (this.app.authenticated) {
        statusPill.textContent = t('companion.statusCasting', { name: this.activePeerName });
        statusPill.className = 'status-pill ok';
      } else if (this.isCompanionOnline) {
        const batt = this.peerDeviceState?.batteryPct >= 0 ? ` · ${this.peerDeviceState.batteryPct}%` : '';
        statusPill.textContent = t('companion.statusOnline', { name: this.activePeerName, batt });
        statusPill.className = 'status-pill ok';
      } else if (connecting) {
        statusPill.textContent = t('companion.statusConnecting');
        statusPill.className = 'status-pill warn';
      } else {
        statusPill.textContent = t('companion.statusIdle');
        statusPill.className = 'status-pill';
      }
    }

    if ($('companionConnectBtn')) $('companionConnectBtn').hidden = false;
    if ($('companionDisconnectBtn')) $('companionDisconnectBtn').hidden = !this.selectedEntry;
    const anyOnline = online || this.pool.list().some(entry => this.isOnline(entry));
    if ($('companionBody')) $('companionBody').hidden = !anyOnline;
    for (const id of ['companionFilesBtn', 'companionStorageBtn', 'companionApkBtn', 'companionDialerBtn']) {
      if ($(id)) $(id).disabled = !online;
    }
    if ($('companionClipboardOwner')) $('companionClipboardOwner').textContent = online ?
      (this.app.authenticated ? t('companion.clipboardOwner', { name: this.activePeerName }) : t('companion.clipboardManual')) : '';
    if ($('companionClipboardBtn')) $('companionClipboardBtn').disabled = !this.isOnline(this.selectedEntry);
    if (!anyOnline) return;

    // 1. Handoff card
    const handoffWrap = $('companionHandoffRow');
    if (handoffWrap) {
      handoffWrap.hidden = !this.handoff;
      if (this.handoff && $('companionHandoffApp')) {
        $('companionHandoffApp').textContent = this.handoff.label;
      }
    }

    // 2. OTP quick copy bar
    const otp = this.notifications.getLatestOtp();
    const otpBar = $('companionOtpBar');
    if (otpBar) {
      otpBar.hidden = !otp;
      if (otp) {
        if ($('companionOtpCode')) $('companionOtpCode').textContent = otp.code;
        if ($('companionOtpFrom')) $('companionOtpFrom').textContent = otp.appLabel;
      }
    }

    // 3. Live Call banner
    const callBanner = $('companionCallBanner');
    if (callBanner) {
      const activeCall = this.callState?.isActive;
      callBanner.hidden = !activeCall;
      if (activeCall) {
        renderCompanionCallBanner(callBanner, this.callState, (act) => this.handleCallHudAction(act));
      }
    }

    // 4. Media remote
    renderCompanionMediaBox(this.mediaState);

    // 5. Notifications list
    renderNotificationsList({
      items: this.aggregateNotifications(),
      onDismiss: (key) => this.dismissNotification(key),
      onCopyOtp: (code) => this.app.copyText(code, t('companion.otpCopiedToast', { code })),
      onInvokeAction: (key, idx) => this.invokeNotificationAction(key, idx),
      onPopoutApp: (pkg, label, key) => {
        if (this.notificationRoute(key)?.source.owner) this.app.launchPopoutByPackage(pkg, label);
      },
      onReply: (key, text) => this.replyToNotification(key, text),
    });
  }

  _syncTrayStatus() {
    if (!this.desktop.enabled || this.app.sessionRole === 'standalone_app') return;
    void this.desktop.updateTrayStatus({
      connected: this.hasControlChannel(),
      deviceName: this.activePeerName,
      unreadCount: this.aggregateNotifications().length,
      callActive: Boolean(this.callState?.isActive),
    });
  }
}
