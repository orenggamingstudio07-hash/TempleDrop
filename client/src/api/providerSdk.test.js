import { describe, it, expect } from 'vitest';
import {
  parseLaunchSession,
  getCurrencySymbol,
  isSessionExpiredError,
} from './providerSdk.js';
import { createTranslator } from '../i18n/translations.js';

describe('Launch & Boot providerSdk helpers', () => {
  it('parses all 10 query parameters with proper defaults', () => {
    const parsed = parseLaunchSession(
      '?token=tok_abc&partner_code=alpha-test&gid=99&game_code=temple-drop&username=Player9&user_id=u123&currency=usd&lang=HI&extsess=ext_9&close_url=https%3A%2F%2Flobby.test%2Fhome'
    );

    expect(parsed).toEqual({
      token: 'tok_abc',
      partnerCode: 'ALPHA-TEST',
      gid: '99',
      gameCode: 'temple-drop',
      username: 'Player9',
      userId: 'u123',
      currency: 'USD',
      lang: 'hi',
      extsess: 'ext_9',
      closeUrl: 'https://lobby.test/home',
    });

    const minimal = parseLaunchSession('?token=t1&partner_code=BETA&gid=7&game_code=temple-drop&username=P1');
    expect(minimal.currency).toBe('INR');
    expect(minimal.lang).toBe('en');
    expect(minimal.userId).toBe('');
    expect(minimal.extsess).toBe('');
    expect(minimal.closeUrl).toBe('');
  });

  it('resolves ISO currency codes to display symbols', () => {
    expect(getCurrencySymbol('INR')).toBe('₹');
    expect(getCurrencySymbol('USD')).toBe('$');
    expect(getCurrencySymbol('EUR')).toBe('€');
    expect(getCurrencySymbol('GBP')).toBe('£');
    expect(getCurrencySymbol('BDT')).toBe('৳');
    expect(getCurrencySymbol('MYR')).toBe('RM');
  });

  it('detects operations ERR-0011..0013 and SESSION_EXPIRED without flagging unauthenticated guest 401', () => {
    expect(isSessionExpiredError({ status: 401, message: 'Authentication required' })).toBe(false);
    expect(isSessionExpiredError(new Error('SESSION_EXPIRED: token expired'))).toBe(true);
    expect(isSessionExpiredError(new Error('ERR-0012 invalid token'))).toBe(true);
    expect(isSessionExpiredError(new Error('Insufficient credits'))).toBe(false);
  });

  it('translates UI strings cleanly with English fallback', () => {
    const hiT = createTranslator('hi');
    expect(hiT('sessionExpiredTitle')).toBe('सत्र समाप्त');
    const unknownT = createTranslator('fr');
    expect(unknownT('howToPlay')).toBe('How to play?');
  });
});
