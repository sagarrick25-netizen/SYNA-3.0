# SYNA role-based provider catalog

> Snapshot reviewed 2026-12-10. The machine-readable candidate inventory is `models.json`. No credentials belong here.

## Routing policy

The router classifies each request locally, filters the matching CHAT, HEAVY, TASK, or LONG role pool by verified capability and context, and then tries candidates in `routing.provider_priority` order. Role pools never fall back to a different role. One provider primary key is used during normal routing; an optional emergency key is a separate final phase for eligible important tasks. Quota estimates are not treated as provider-authoritative values.

## Provider evidence and current status

| Provider | Current status | Catalog/API evidence |
|---|---|---|
| Gemini | Enabled; native adapter | Official model list and native GenerateContent APIs. Model availability and account quota still require a real authenticated request. |
| Groq | Enabled; Chat Completions adapter | Official model list endpoint and supported-model table. Official docs expose context/output limits and tool-use support for the configured GPT-OSS and Qwen candidates. Account Limits remains authoritative for quotas. |
| OpenRouter | Enabled; Chat Completions adapter | Official `/api/v1/models` catalog includes context, architecture, pricing and supported parameters. Nemotron 3.5 Super VL, Nemotron 3.5 Lightning and Gemma 4 26B have current official model pages. Per-account access is not guaranteed. |
| NVIDIA NIM | Provider enabled, supplied model candidates disabled pending exact-ID/account verification | Official NIM reference confirms `https://integrate.api.nvidia.com/v1/chat/completions`. No catalog URL is configured because a supported model-list endpoint was not established in the current official docs review. Do not add publisher prefixes by guessing. |
| OpenCode Zen | Disabled; adapter marked unverified | The supplied `/zen/v1` base and Chat Completions compatibility were not verified. No catalog request or inference fallback is attempted. |
| SambaNova | Disabled pending protocol/model verification | Existing adapter is retained, but no live catalog or request verification was performed in this phase. |
| Hugging Face | Disabled and excluded from remote fallback | Reserved as a future local-model extension. No remote inference or model download is used. |
| OpenAI | Disabled by default | Remains optional; it can only be used when explicitly configured and enabled. |

## Candidate enablement

Enabled candidate records in `models.json` are user-supplied exact IDs whose current official catalog/documentation evidence supports their configured role and protocol. TASK capability flags are enabled only where model-level tool support is verified. Other user-supplied IDs remain present with `verification_status: needs_test` and `enabled: false`; they are not silently replaced. The exact OpenRouter `nvidia/nemotron-3.5-lightning:free` ID, 1M context, 65,536 output limit, tool support, and zero listed token price are now confirmed in its official model page; its record remains disabled until authenticated account access is verified.

Current authenticated provider availability is still **NOT TESTED**. The background catalog refresh only records exact IDs and context metadata from the configured Gemini, Groq, and OpenRouter catalog endpoints. It never enables a model, changes role membership, or claims that tools/vision work merely because an ID is listed.

## Quota and context interpretation

- `contextWindow` and `maxOutputTokens` are model limits, not API quota.
- RPM/RPD/TPM/TPD remain unknown unless actual response headers or explicit provider evidence supplies them.
- Local cooldown counters are scoped to the configured provider, model, and credential fingerprint; they do not claim to be an account-wide provider balance.
- LONG routes require enough known context for estimated input plus output and the configured minimum. Unknown or insufficient context does not qualify a model for LONG.
- The request-size estimate is heuristic; exact tokenizer counts are not available for every provider.

## Official sources reviewed

- [Gemini models](https://ai.google.dev/gemini-api/docs/models) and [Models API](https://ai.google.dev/api/models)
- [Groq supported models](https://console.groq.com/docs/models), [tool use](https://console.groq.com/docs/tool-use/overview), and [rate limits](https://console.groq.com/docs/rate-limits)
- [OpenRouter model catalog API](https://openrouter.ai/docs/api/api-reference/models/get-models), [Gemma 4 26B free variant](https://openrouter.ai/google/gemma-4-26b-a4b-it%3Afree/providers), [Nemotron 3.5 Super VL](https://openrouter.ai/nvidia/nemotron-3.5-super-vl%3Afree), and [Nemotron 3.5 Lightning](https://openrouter.ai/nvidia/nemotron-3.5-lightning%3Afree)
- [NVIDIA NIM LLM API reference](https://docs.api.nvidia.com/nim/reference/llm-apis)
- [OpenCode Zen model documentation](https://opencode.ai/docs/console/models/)

These pages establish documented IDs/protocol metadata where stated. They do not establish that the current SYNA user's credentials, region, tier, or account can access each model. No live provider calls were made for this configuration update.
