'use strict';

/**
 * SYNA Google OAuth broker (reference implementation, Node 18+).
 *
 * Purpose: keep GOOGLE_GMAIL_WEB_CLIENT_SECRET off the Android device while
 * supporting Gmail and YouTube OAuth with PKCE, state validation, refresh and
 * revocation. Deploy this service over HTTPS (TLS terminated by a reverse proxy
 * is fine) and configure the public HTTPS redirect URI in Google Cloud Console:
 *
 *   https://YOUR_BROKER_HOST/oauth/google/callback
 *
 * Environment (server-side only; never commit real values):
 *   PORT (default 8080)
 *   GOOGLE_GMAIL_WEB_CLIENT_ID
 *   GOOGLE_GMAIL_WEB_CLIENT_SECRET
 *   GOOGLE_GMAIL_REDIRECT_URI   (must be exactly the HTTPS callback above)
 *   SYNA_BROKER_ALLOWED_ORIGINS (optional comma list; defaults to app redirect)
 */

const http = require('http');
const crypto = require('crypto');
const { URL, URLSearchParams } = require('url');

const PORT = Number(process.env.PORT || 8080);
const CLIENT_ID = (process.env.GOOGLE_GMAIL_WEB_CLIENT_ID || '').trim();
const CLIENT_SECRET = (process.env.GOOGLE_GMAIL_WEB_CLIENT_SECRET || '').trim();
const REDIRECT_URI = (process.env.GOOGLE_GMAIL_REDIRECT_URI || '').trim();

if (!CLIENT_ID || !CLIENT_SECRET || !REDIRECT_URI) {
  console.error('Missing GOOGLE_GMAIL_WEB_CLIENT_ID, GOOGLE_GMAIL_WEB_CLIENT_SECRET or GOOGLE_GMAIL_REDIRECT_URI');
  process.exit(1);
}
if (!REDIRECT_URI.startsWith('https://')) {
  console.error('GOOGLE_GMAIL_REDIRECT_URI must be HTTPS');
  process.exit(1);
}

const pending = new Map(); // state -> { challenge, redirectUri, clientId, service, createdAt }
const handshakes = new Map(); // handshake -> { tokens, state, challenge, createdAt }
const TTL_MS = 10 * 60 * 1000;
const MAX_BODY = 64 * 1024;
const ALLOWED_SCOPES = new Set([
  'openid',
  'email',
  'https://www.googleapis.com/auth/gmail.readonly',
  'https://www.googleapis.com/auth/gmail.compose',
  'https://www.googleapis.com/auth/gmail.send',
  'https://www.googleapis.com/auth/gmail.modify',
  'https://www.googleapis.com/auth/youtube.readonly',
  'https://www.googleapis.com/auth/yt-analytics.readonly'
]);

function cleanup() {
  const now = Date.now();
  for (const [key, value] of pending) if (now - value.createdAt > TTL_MS) pending.delete(key);
  for (const [key, value] of handshakes) if (now - value.createdAt > TTL_MS) handshakes.delete(key);
}
setInterval(cleanup, 60 * 1000).unref();

function json(res, status, body) {
  const data = JSON.stringify(body);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    'Content-Length': Buffer.byteLength(data)
  });
  res.end(data);
}

function readJson(req) {
  return new Promise((resolve, reject) => {
    let total = 0;
    const chunks = [];
    req.on('data', (chunk) => {
      total += chunk.length;
      if (total > MAX_BODY) {
        reject(new Error('body_too_large'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}'));
      } catch (_) {
        reject(new Error('invalid_json'));
      }
    });
    req.on('error', reject);
  });
}

function sha256Base64Url(value) {
  return crypto.createHash('sha256').update(value, 'ascii').digest('base64url');
}

function randomToken(bytes = 32) {
  return crypto.randomBytes(bytes).toString('base64url');
}

function safeEqual(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string') return false;
  const x = Buffer.from(a);
  const y = Buffer.from(b);
  return x.length === y.length && crypto.timingSafeEqual(x, y);
}

function redirectUriFor(requestedRedirect) {
  // Only the configured public HTTPS redirect URI is accepted for token exchange.
  if (requestedRedirect && requestedRedirect !== REDIRECT_URI) return null;
  return REDIRECT_URI;
}

async function tokenExchange(code, verifier, redirectUri) {
  const body = new URLSearchParams({
    code,
    client_id: CLIENT_ID,
    client_secret: CLIENT_SECRET,
    redirect_uri: redirectUri,
    grant_type: 'authorization_code',
    code_verifier: verifier
  });
  const response = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body
  });
  if (!response.ok) throw new Error('google_token_exchange_failed');
  return response.json();
}

async function fetchEmail(accessToken) {
  const response = await fetch('https://openidconnect.googleapis.com/v1/userinfo', {
    headers: { Authorization: `Bearer ${accessToken}` }
  });
  if (!response.ok) return '';
  const data = await response.json();
  return typeof data.email === 'string' ? data.email : '';
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url, 'https://broker.invalid');
    const origin = req.headers.origin;

    if (req.method === 'GET' && url.pathname === '/health') {
      return json(res, 200, { ok: true, configured: Boolean(CLIENT_ID && CLIENT_SECRET && REDIRECT_URI) });
    }

    if (req.method === 'GET' && url.pathname === '/oauth/google/start') {
      const clientId = url.searchParams.get('client_id') || '';
      const redirectUri = redirectUriFor(url.searchParams.get('redirect_uri') || '');
      const state = url.searchParams.get('state') || '';
      const challenge = url.searchParams.get('code_challenge') || '';
      const method = url.searchParams.get('code_challenge_method') || '';
      const scopes = (url.searchParams.get('scope') || '').split(/\s+/).filter(Boolean);
      const responseType = url.searchParams.get('response_type') || '';
      const service = (url.searchParams.get('service') || '').toLowerCase();
      if (clientId !== CLIENT_ID || !redirectUri || responseType !== 'code' || method !== 'S256' ||
          !/^[A-Za-z0-9_-]{43,128}$/.test(state) || !/^[A-Za-z0-9_-]{43,128}$/.test(challenge) ||
          scopes.length === 0 || scopes.some((scope) => !ALLOWED_SCOPES.has(scope)) ||
          (service !== 'gmail' && service !== 'youtube')) {
        return json(res, 400, { error: 'invalid_authorize_request' });
      }
      pending.set(state, { challenge, redirectUri, clientId, service, createdAt: Date.now() });
      const google = new URL('https://accounts.google.com/o/oauth2/v2/auth');
      google.searchParams.set('client_id', CLIENT_ID);
      google.searchParams.set('redirect_uri', REDIRECT_URI);
      google.searchParams.set('response_type', 'code');
      google.searchParams.set('scope', scopes.join(' '));
      google.searchParams.set('state', state);
      google.searchParams.set('code_challenge', challenge);
      google.searchParams.set('code_challenge_method', 'S256');
      google.searchParams.set('access_type', 'offline');
      google.searchParams.set('prompt', 'consent');
      google.searchParams.set('include_granted_scopes', 'true');
      res.writeHead(302, { Location: google.toString(), 'Cache-Control': 'no-store' });
      return res.end();
    }

    if (req.method === 'GET' && url.pathname === '/oauth/google/callback') {
      const state = url.searchParams.get('state') || '';
      const record = pending.get(state);
      pending.delete(state);
      if (!record) return json(res, 400, { error: 'invalid_or_expired_state' });
      const error = url.searchParams.get('error');
      const appCallback = new URL('syna://cloud-oauth');
      appCallback.searchParams.set('provider', record.service);
      appCallback.searchParams.set('state', state);
      if (error) {
        appCallback.searchParams.set('error', error.slice(0, 60));
        res.writeHead(302, { Location: appCallback.toString(), 'Cache-Control': 'no-store' });
        return res.end();
      }
      // The auth code is kept server-side; the app receives only a one-time handshake
      // that is bound to the PKCE verifier it generated.
      const handshake = randomToken(32);
      handshakes.set(handshake, {
        code: url.searchParams.get('code') || '',
        state,
        challenge: record.challenge,
        service: record.service,
        redirectUri: record.redirectUri,
        createdAt: Date.now()
      });
      appCallback.searchParams.set('handshake', handshake);
      res.writeHead(302, { Location: appCallback.toString(), 'Cache-Control': 'no-store' });
      return res.end();
    }

    if (req.method === 'POST' && url.pathname === '/oauth/google/exchange') {
      const body = await readJson(req);
      const handshake = typeof body.handshake === 'string' ? body.handshake : '';
      const state = typeof body.state === 'string' ? body.state : '';
      const verifier = typeof body.code_verifier === 'string' ? body.code_verifier : '';
      const clientId = typeof body.client_id === 'string' ? body.client_id : '';
      const record = handshakes.get(handshake);
      handshakes.delete(handshake);
      if (!record || record.createdAt + TTL_MS < Date.now() || body.state !== record.state ||
          !safeEqual(state, record.state) || clientId !== CLIENT_ID ||
          !/^[A-Za-z0-9._~-]{43,128}$/.test(verifier) || sha256Base64Url(verifier) !== record.challenge ||
          !record.code || redirectUriFor(typeof body.redirect_uri === 'string' ? body.redirect_uri : null) !== record.redirectUri) {
        return json(res, 400, { error: 'invalid_handshake_or_pkce' });
      }
      const tokens = await tokenExchange(record.code, verifier, record.redirectUri);
      if (!tokens.access_token) return json(res, 502, { error: 'missing_access_token' });
      const email = await fetchEmail(tokens.access_token);
      if (!email) return json(res, 502, { error: 'missing_email' });
      return json(res, 200, {
        access_token: tokens.access_token,
        refresh_token: tokens.refresh_token || '',
        expires_in: Number(tokens.expires_in || 3600),
        scope: tokens.scope || '',
        email
      });
    }

    if (req.method === 'POST' && url.pathname === '/oauth/google/refresh') {
      const body = await readJson(req);
      const refreshToken = typeof body.refresh_token === 'string' ? body.refresh_token : '';
      const clientId = typeof body.client_id === 'string' ? body.client_id : '';
      if (!refreshToken || refreshToken.length > 4096 || clientId !== CLIENT_ID) {
        return json(res, 400, { error: 'invalid_refresh_request' });
      }
      const form = new URLSearchParams({
        client_id: CLIENT_ID,
        client_secret: CLIENT_SECRET,
        refresh_token: refreshToken,
        grant_type: 'refresh_token'
      });
      const response = await fetch('https://oauth2.googleapis.com/token', {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: form
      });
      if (!response.ok) return json(res, 401, { error: 'refresh_failed' });
      const tokens = await response.json();
      if (!tokens.access_token) return json(res, 502, { error: 'missing_access_token' });
      return json(res, 200, {
        access_token: tokens.access_token,
        refresh_token: tokens.refresh_token || '',
        expires_in: Number(tokens.expires_in || 3600),
        scope: tokens.scope || ''
      });
    }

    if (req.method === 'POST' && url.pathname === '/oauth/google/revoke') {
      const body = await readJson(req);
      const refreshToken = typeof body.refresh_token === 'string' ? body.refresh_token : '';
      if (refreshToken && refreshToken.length <= 4096) {
        await fetch('https://oauth2.googleapis.com/revoke', {
          method: 'POST',
          headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
          body: new URLSearchParams({ token: refreshToken })
        }).catch(() => null);
      }
      return json(res, 200, { ok: true });
    }

    if (origin) {
      // No CORS access is required for the native WebView; reject cross-origin browser calls.
      return json(res, 403, { error: 'forbidden' });
    }
    return json(res, 404, { error: 'not_found' });
  } catch (_) {
    return json(res, 500, { error: 'broker_error' });
  }
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`SYNA Google OAuth broker listening on port ${PORT}`);
});
