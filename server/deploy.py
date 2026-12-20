#!/usr/bin/env python3
"""Deploy the backup endpoint to Cloudflare, without wrangler.

Needs in the environment:
  CF_TOKEN       a Cloudflare API token with Workers Scripts:Edit and R2:Edit
  CF_ACCOUNT     the account id
  TG_BOT_TOKEN   the bot token
  TG_CHAT_ID     the private channel id

Run:  CF_TOKEN=... CF_ACCOUNT=... TG_BOT_TOKEN=... TG_CHAT_ID=... python3 deploy.py

It creates the bucket if it is missing, uploads worker.js with its bindings and
secrets, turns on the workers.dev address, and prints the URL to put in
BACKUP_ENDPOINT in GalleryUploader.java. Running it again just updates the
Worker; the bucket is left alone if it already exists.
"""

import json
import os
import sys
import urllib.error
import urllib.request
import uuid

API = "https://api.cloudflare.com/client/v4"
SCRIPT = "rafiqa-backup"
BUCKET = os.environ.get("R2_BUCKET", "").strip()
HERE = os.path.dirname(os.path.abspath(__file__))

SUPABASE_URL = "https://mtdpbymvnqtpvmzbpnve.supabase.co"
# The publishable key ships inside the app already; it is not a secret. The
# Worker only uses it as the apikey header while checking the caller's token.
SUPABASE_PUBLISHABLE = "sb_publishable_JBngLdLiMF6Vz6PiCDLkOg_mXTnJN9S"


def call(method, path, token, body=None, ctype="application/json", raw=None):
    data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
    req = urllib.request.Request(
        API + path, method=method, data=data,
        headers={"Authorization": "Bearer " + token, "Content-Type": ctype},
    )
    try:
        with urllib.request.urlopen(req, timeout=90) as r:
            body = r.read()
            return json.loads(body.decode()) if body else {}
    except urllib.error.HTTPError as e:
        text = e.read().decode()
        raise SystemExit(f"{method} {path} -> {e.code}\n{text[:600]}")


def need(name):
    v = os.environ.get(name, "").strip()
    if not v:
        raise SystemExit(f"missing {name}")
    return v


def main():
    token = need("CF_TOKEN")
    account = need("CF_ACCOUNT")
    tg_token = need("TG_BOT_TOKEN")
    tg_chat = need("TG_CHAT_ID")

    # 1. the bucket, if we are using R2 at all
    bindings = [
        {"type": "plain_text", "name": "SUPABASE_URL", "text": SUPABASE_URL},
        {"type": "plain_text", "name": "SUPABASE_ANON_KEY", "text": SUPABASE_PUBLISHABLE},
    ]
    # the index namespace
    kv = call("GET", f"/accounts/{account}/storage/kv/namespaces?per_page=100", token)
    ns = [n for n in (kv.get("result") or []) if n.get("title") == "rafiqa-index"]
    if not ns:
        ns = [call("POST", f"/accounts/{account}/storage/kv/namespaces", token, {"title": "rafiqa-index"})["result"]]
        print("index namespace created")
    nsid = ns[0]["id"]
    bindings.append({"type": "kv_namespace", "name": "INDEX", "namespace_id": nsid})

    if BUCKET:
        got = call("GET", f"/accounts/{account}/r2/buckets", token)
        names = [b.get("name") for b in (got.get("result") or [])]
        if BUCKET not in names:
            call("POST", f"/accounts/{account}/r2/buckets", token, {"name": BUCKET})
            print("bucket created:", BUCKET)
        else:
            print("bucket already there:", BUCKET)
        bindings.append({"type": "r2_bucket", "name": "BACKUP", "bucket_name": BUCKET})
    else:
        print("R2 skipped: no bucket given, so only Telegram is used")

    # 2. the script, with its bindings and its public vars
    bindings.append({"type": "durable_object_namespace", "name": "SWITCH", "class_name": "Switch"})
    metadata = {
        "main_module": "worker.js",

        "compatibility_date": "2026-12-01",
        "bindings": bindings,
    }
    if os.environ.get("MIGRATE") == "1":
        metadata["migrations"] = {"new_tag": os.environ.get("MIGRATE_TAG", "v1"),
                                  "new_sqlite_classes": ["Switch"]}
    with open(os.path.join(HERE, "worker.js"), "rb") as f:
        worker = f.read()

    boundary = "----rafiqa" + uuid.uuid4().hex
    parts = []
    parts.append(
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"metadata\"\r\n"
        f"Content-Type: application/json\r\n\r\n{json.dumps(metadata)}\r\n".encode()
    )
    parts.append(
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"worker.js\"; "
        f"filename=\"worker.js\"\r\nContent-Type: application/javascript+module\r\n\r\n".encode()
        + worker + b"\r\n"
    )
    parts.append(f"--{boundary}--\r\n".encode())
    body = b"".join(parts)
    call("PUT", f"/accounts/{account}/workers/scripts/{SCRIPT}", token,
         ctype=f"multipart/form-data; boundary={boundary}", raw=body)
    print("worker uploaded:", SCRIPT)

    # 3. the two secrets
    panel = os.environ.get("PANEL_SECRET") or (open("/tmp/panel_secret.txt").read().strip() if os.path.exists("/tmp/panel_secret.txt") else "")
    pairs = [("TELEGRAM_BOT_TOKEN", tg_token), ("TELEGRAM_CHAT_ID", tg_chat)]
    if panel:
        pairs.append(("PANEL_SECRET", panel))
    for name, value in pairs:
        call("PUT", f"/accounts/{account}/workers/scripts/{SCRIPT}/secrets", token,
             {"name": name, "text": value, "type": "secret_text"})
        print("secret set:", name)

    # 3b. the cron trigger: once a minute, for the sign-in notices
    call("PUT", f"/accounts/{account}/workers/scripts/{SCRIPT}/schedules", token,
         [{"cron": "* * * * *"}])
    print("cron set: every minute")

    # 4. the workers.dev address
    call("POST", f"/accounts/{account}/workers/scripts/{SCRIPT}/subdomain", token, {"enabled": True})
    sub = call("GET", f"/accounts/{account}/workers/subdomain", token).get("result", {}).get("subdomain")
    if not sub:
        raise SystemExit("worker uploaded but the account has no workers.dev subdomain yet")
    url = f"https://{SCRIPT}.{sub}.workers.dev"
    print("endpoint:", url)
    print("health check:", url + "/health")


if __name__ == "__main__":
    sys.exit(main())
