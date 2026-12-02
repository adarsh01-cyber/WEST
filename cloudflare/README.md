# WEST gateway (v0.5.26)

Render stays the room authority. Cloudflare is an optional HTTP/WebSocket edge route to the same Render instance; the app falls back to direct Render connectivity. Room state is not replicated and a Render origin outage still affects Together. Durable Objects here enforce a global AI quota, not room ownership. Existing room codes, authentication and invites are unchanged.

Deployment on Cloudflare Workers Free:
1. From this directory run `node --test src/index.test.mjs`.
2. Authenticate using `npx wrangler login`, then `npx wrangler deploy`.
3. Optional AI: set GEMINI_MODEL to a currently available free-tier model in wrangler.toml; configure `npx wrangler secret put GEMINI_API_KEY` and redeploy. Do not enable billing if a zero-cost guarantee is required. Set AI_DAILY_LIMIT below your actual model quota. The public endpoint has a bounded global budget, not per-user entitlement; public traffic can exhaust it. Add provider-side abuse controls before a public launch.
4. Set the GitHub Actions repository variable WEST_GATEWAY_URL to the deployed HTTPS workers.dev origin (no trailing path). Rebuild the app. Without it, Render remains direct and AI is hidden.
5. Verify real device room create/join, WebSocket forwarding, reconnect through both paths, host controls, and AI quota failure before publishing. Do not use an automatic ping to keep free Render awake.

Only explicit AI search requests send typed text to Gemini; local history and playlists stay on-device. Do not use AI for playback correctness. Google may use free-tier requests to improve its products; tell users before enabling. External music metadata services are not enabled in this version; ranking remains on-device.

Signing: supply the existing release keystore and all three signing environment variables; do not generate a new key for an update. Never commit private key material. Existing cache preferences are preserved; default changes apply to fresh/unset preferences. Cache limits take effect on process restart.
