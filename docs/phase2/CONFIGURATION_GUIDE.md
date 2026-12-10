# SYNA 3.1 Configuration Guide

> No secrets belong in this file. Last updated: 2026-12-08.

## Files

| File | Tracked | Responsibility |
|---|---|---|
| `.env` | **No** (git-ignored) | API keys and router switches |
| `.env.example` | Yes | Documented template |
| `models.json` | Yes | Provider and model catalog (no secrets) |
| `app/src/main/java/.../config/RootConfig.kt` | Yes | Catalog parser and credential reference definitions |
| `app/build.gradle.kts` | Yes | `generateSynaConfig` packages `models.json` only |

The APK does not contain `.env`. Open Settings → Provider Configuration → Choose `.env file` to import configured primary and emergency credentials into Android Keystore-backed app storage. Only configured credential references are imported; values never go to the WebView. Model roles and exact IDs remain in `models.json` and require a rebuild to change. The ignored root `.env` is a development/import source, not an APK input.

## Adding an API key

1. Add the provider's configured primary reference to root `.env`, for example `GROQ_API_KEY=...`.
2. Optional: add its separately named emergency reference, for example `GROQ_EMERGENCY_API_KEY=...`.
3. Import the `.env` file from Settings on the device. The app stores the keys in encrypted app-private storage.

Blank values are ignored. The template contains no values. Never put live values in tracked files or share a credential-bearing `.env` file.

## Primary and emergency credential policy

Normal routing uses one configured primary key per provider. It does not load-balance numbered keys. An emergency key is separate and considered only for an eligible important task after normal routes are exhausted and the failure policy permits it. Credentials remain provider-scoped.

## Adding a model

1. Open `models.json`.
2. Add or update the exact `provider::model-id` entry under `model_catalog`.
3. Add its exact reference to one or more role arrays under `routing.roles`.
4. Set capability evidence to `verified` only with provider/model-specific evidence; leave unknown capability values unverified.

The router only uses IDs you enter; it never guesses or substitutes a model ID.

## Enabling / disabling

- Provider: `"enabled": true|false`.
- Model: `"enabled": true|false`.
- Priority: lower `priority` number is tried first.

## Changing the primary provider

Set `SYNA_PRIMARY_PROVIDER` in `.env` (or `routing.primaryProvider` in `models.json`; `.env` wins).

## Fallback preferences

Edit `routing.provider_priority` in `models.json`; priority is applied within each role after capability and context filtering. The router never substitutes a different role when a role pool is exhausted.

## Adding a new provider

1. Add an entry under `providers` in `models.json` with `baseUrl`, `apiKeyEnvPrefix`, `pricingType`.
2. Add its keys to `.env` / `.env.example`.
3. Add a provider-specific adapter or use an existing adapter only after its endpoint, authentication, request and response format are verified.
4. Add catalog refresh support only if an official model-list endpoint and authentication method are documented.

## Adding a new provider adapter

`ProviderStreamingTransport` selects the request/stream protocol by configured provider adapter. Keep distinct wire formats isolated; do not assume a provider's endpoint, catalog, tool schema or stream events are interchangeable.
