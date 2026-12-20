# Rafiq photo backup endpoint

One small Cloudflare Worker. The app sends the original file here; the Worker
sends it on: 20 MB and under goes to a private Telegram channel through the bot,
anything bigger goes to an R2 bucket. The bot token and the R2 credentials live
only here, so the app never carries them.

The 20 MB line is not arbitrary. A Telegram bot can only download files up to
20 MB, so a file above that would be stored but not retrievable.

## What it needs

| Name | Kind | What it is |
| --- | --- | --- |
| `SUPABASE_URL` | var (set) | the project URL |
| `SUPABASE_ANON_KEY` | secret | project anon key, used only to verify the caller's token |
| `TELEGRAM_BOT_TOKEN` | secret | bot token |
| `TELEGRAM_CHAT_ID` | secret | the private channel the bot posts to |
| `BACKUP` | R2 binding | bucket `rafiqa-backup` |

## Deploy

    cd server
    npx wrangler r2 bucket create rafiqa-backup
    npx wrangler secret put SUPABASE_ANON_KEY
    npx wrangler secret put TELEGRAM_BOT_TOKEN
    npx wrangler secret put TELEGRAM_CHAT_ID
    npx wrangler deploy

The app gets the deployed URL in one constant (`BACKUP_ENDPOINT` in
`GalleryUploader.java`). Until that constant is set, the app keeps using its
current path.

## Routes

- `GET /health` -> `{"ok":true}`
- `POST /upload?media_id=<id>` with `Authorization: Bearer <supabase access token>`
  and the raw file as the body -> `{"path":"<user>/<media>.<ext>","dest":"tg:<message id>"|"r2:<key>"}`

The Worker checks the token against Supabase, then checks that this user has
photo backup switched on and is not paused, and refuses otherwise. It does not
trust anything the app says about who it is.
