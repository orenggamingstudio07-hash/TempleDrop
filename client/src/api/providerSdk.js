import { ProviderGameSDK } from '@gamotech/game-sdk-client';

const API_BASE = (import.meta.env.VITE_API_URL || '').replace(/\/+$/, '');

const CURRENCY_SYMBOLS = {
  INR: '₹',
  USD: '$',
  EUR: '€',
  GBP: '£',
  BDT: '৳',
  PKR: '₨',
  NPR: '₨',
  LKR: 'Rs',
  THB: '฿',
  PHP: '₱',
  VND: '₫',
  JPY: '¥',
  CNY: '¥',
  KRW: '₩',
  IDR: 'Rp',
  MYR: 'RM',
  TRY: '₺',
  BRL: 'R$',
  NGN: '₦',
  RUB: '₽',
  AED: 'AED',
  SAR: 'SAR',
};

export function getCurrencySymbol(currencyCode = 'INR') {
  const code = String(currencyCode || 'INR').trim().toUpperCase();
  if (CURRENCY_SYMBOLS[code]) {
    return CURRENCY_SYMBOLS[code];
  }
  try {
    const parts = new Intl.NumberFormat('en', {
      style: 'currency',
      currency: code,
      currencyDisplay: 'narrowSymbol',
    }).formatToParts(0);
    const sym = parts.find((p) => p.type === 'currency')?.value;
    if (sym) return sym;
  } catch {
    // Invalid or non-ISO code falls back to the code itself
  }
  return code || '₹';
}

export function isSessionExpiredError(err) {
  if (!err) return false;
  const msg = String(err.message || err).toUpperCase();
  return (
    msg.includes('SESSION_EXPIRED') ||
    msg.includes('ERR-0011') ||
    msg.includes('ERR-0012') ||
    msg.includes('ERR-0013')
  );
}

export function parseLaunchSession(search = typeof window !== 'undefined' ? window.location.search : '') {
  if (!search) return null;
  const params = new URLSearchParams(search);
  const token = params.get('token') || params.get('sessionToken');
  if (!token) return null;

  const rawCurrency = (params.get('currency') || 'INR').trim().toUpperCase();
  const rawLang = (params.get('lang') || 'en').trim().toLowerCase();

  return {
    token: token.trim(),
    partnerCode: (params.get('partner_code') || '').trim().toUpperCase(),
    gid: (params.get('gid') || '').trim(),
    gameCode: (params.get('game_code') || 'temple-drop').trim() || 'temple-drop',
    username: (params.get('username') || '').trim(),
    userId: (params.get('user_id') || '').trim(),
    currency: rawCurrency || 'INR',
    lang: rawLang || 'en',
    extsess: (params.get('extsess') || '').trim(),
    closeUrl: (params.get('close_url') || '').trim(),
  };
}

export function exitGame(closeUrl) {
  if (!closeUrl) return window.close();
  let safeUrl = null;
  try {
    const parsed = new URL(closeUrl, typeof window !== 'undefined' ? window.location.origin : 'https://localhost');
    if (parsed.protocol === 'http:' || parsed.protocol === 'https:') {
      safeUrl = parsed.toString();
    }
  } catch {
    return window.close();
  }
  if (!safeUrl) return window.close();
  try {
    (window.top || window).location.href = safeUrl;
  } catch {
    window.location.href = safeUrl;
  }
}

class ProviderSdkBridge {
  constructor() {
    this.sdk = null;
    this.session = null;
    this.launchSession = null;
    this.authoritativeBalanceCents = null;
    this.opsEnabled = false;
    this.initialized = false;
    this.initPromise = null;
    this.tableCreated = false;
    this.activeRoundId = null;
  }

  getLaunchHeaders() {
    const launch = this.getLaunchSession();
    if (!launch?.token) return {};
    const headers = { 'X-Launch-Token': launch.token };
    if (launch.partnerCode) headers['X-Partner-Code'] = launch.partnerCode;
    if (launch.gid) headers['X-Launch-Gid'] = launch.gid;
    if (launch.gameCode) headers['X-Launch-Game-Code'] = launch.gameCode;
    if (launch.username) headers['X-Launch-Username'] = launch.username;
    if (launch.userId) headers['X-Launch-User-Id'] = launch.userId;
    if (launch.currency) headers['X-Launch-Currency'] = launch.currency;
    if (launch.lang) headers['X-Launch-Lang'] = launch.lang;
    if (launch.extsess) headers['X-Launch-Extsess'] = launch.extsess;
    return headers;
  }

  hasSessionTokenInUrl() {
    if (typeof window === 'undefined') return false;
    const params = new URLSearchParams(window.location.search);
    return Boolean(params.get('token') || params.get('sessionToken'));
  }

  getLaunchSession() {
    if (!this.launchSession) {
      this.launchSession = parseLaunchSession();
      if (this.launchSession?.lang && typeof document !== 'undefined') {
        document.documentElement.lang = this.launchSession.lang;
      }
    }
    return this.launchSession;
  }

  isActive() {
    return this.initialized && Boolean(this.sdk) && Boolean(this.session);
  }

  async initIfPresent() {
    if (!this.hasSessionTokenInUrl()) {
      return null;
    }
    if (this.initPromise) {
      return this.initPromise;
    }
    this.initPromise = this._doInitIfPresent();
    return this.initPromise;
  }

  async _doInitIfPresent() {
    const launch = this.getLaunchSession();
    let sessionExpired = false;
    if (launch?.token) {
      // Forward launch session parameters to our game backend only (never call /api/v1/wallet/* from browser)
      try {
        const launchRes = await fetch(`${API_BASE}/api/game/launch/session`, {
          method: 'POST',
          credentials: 'include',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(launch),
        });
        if (launchRes.status === 401) {
          sessionExpired = true;
        } else if (launchRes.ok) {
          const launchData = await launchRes.json();
          this.opsEnabled = Boolean(launchData?.opsEnabled);
          if (typeof launchData?.authoritativeBalanceCents === 'number') {
            this.authoritativeBalanceCents = launchData.authoritativeBalanceCents;
          }
        }
      } catch {
        // Keep launch non-fatal on transient local errors
      }
    }

    if (sessionExpired) {
      this.initialized = true;
      return { ...launch, sessionExpired: true };
    }

    const params = new URLSearchParams(window.location.search);
    if (!params.get('sessionToken')) {
      this.initialized = true;
      return {
        ...launch,
        opsEnabled: this.opsEnabled,
        authoritativeBalanceCents: this.authoritativeBalanceCents,
      };
    }

    try {
      const res = await fetch(`${API_BASE}/api/game/provider-config`, {
        credentials: 'include',
      });
      if (!res.ok) return launch;
      const cfg = await res.json();
      if (!cfg?.enabled || !cfg?.providerApiUrl) return launch;

      this.sdk = new ProviderGameSDK({ apiBaseUrl: cfg.providerApiUrl });
      this.session = await this.sdk.initFromUrl();
      this.sdk.attachUnloadHandler();
      this.initialized = true;

      try {
        await this.sdk.createTable({
          gameCode: launch?.gameCode || cfg.gameCode || 'temple-drop',
        });
        this.tableCreated = true;
      } catch {
        // Table creation is best-effort telemetry
      }

      return this.session;
    } catch {
      return launch;
    }
  }

  async notifyRoundStart({ roundId, betAmount }) {
    if (!this.isActive()) return null;
    try {
      const targetRoundId = roundId || (await this.sdk.createRound({}));
      this.activeRoundId = targetRoundId;
      await this.sdk.startRound({ roundId: targetRoundId, betAmount });
      return targetRoundId;
    } catch {
      return null;
    }
  }

  async notifyRoundEnd({ roundId, payout, result }) {
    if (!this.isActive()) return;
    const targetRoundId = roundId || this.activeRoundId;
    if (!targetRoundId) return;
    try {
      await this.sdk.endRound({ roundId: targetRoundId, payout, result });
    } catch {
      // Non-fatal telemetry failure
    } finally {
      this.activeRoundId = null;
    }
  }
}

export const providerSdkBridge = new ProviderSdkBridge();
