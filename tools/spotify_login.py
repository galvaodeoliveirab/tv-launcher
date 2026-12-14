#!/usr/bin/env python3
"""Links the record player (MusicActivity) to a Spotify account, once on the computer (every 6 months: Spotify's limit).

Needs spotify_client_id in config.properties (developer.spotify.com/dashboard, redirect URI http://127.0.0.1:8898/callback).
Opens Spotify's own sign-in page in the browser and saves spotify_refresh_token in config.properties (gitignored). PKCE: no
client secret. Prints no token.
"""
import base64, hashlib, http.server, json, os, re, secrets, ssl, sys, urllib.parse, urllib.request, webbrowser

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CONFIG = os.path.join(ROOT, "config.properties")
REDIRECT = "http://127.0.0.1:8898/callback"
SCOPES = ("user-read-playback-state user-modify-playback-state user-read-currently-playing user-read-recently-played "
          "playlist-read-private playlist-read-collaborative user-library-read")


def main():
    text = open(CONFIG, encoding="utf-8").read()
    m = re.search(r"^\s*spotify_client_id\s*=\s*([0-9a-f]{32})\s*$", text, re.M)
    if not m:
        sys.exit("Falta spotify_client_id (32 caracteres) no config.properties.")
    client = m.group(1)
    verifier = secrets.token_urlsafe(64)[:96]
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    state = secrets.token_urlsafe(16)
    got = {}

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            url = urllib.parse.urlparse(self.path)
            q = urllib.parse.parse_qs(url.query)
            ok = url.path == "/callback" and secrets.compare_digest(q.get("state", [""])[0], state)
            if ok:
                got.update({k: v[0] for k, v in q.items()})
            self.send_response(200 if ok else 404)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.end_headers()
            self.wfile.write("<p style='font:20px sans-serif;margin:3em'>Pronto. Pode fechar esta aba.</p>".encode() if ok else b"")

        def log_message(self, *a):
            pass

    server = http.server.HTTPServer(("127.0.0.1", 8898), Handler)
    server.timeout = 300
    url = "https://accounts.spotify.com/authorize?" + urllib.parse.urlencode({
        "client_id": client, "response_type": "code", "redirect_uri": REDIRECT, "scope": SCOPES, "state": state,
        "code_challenge_method": "S256", "code_challenge": challenge})
    print("Abrindo o Spotify no navegador…")
    webbrowser.open(url)
    for _ in range(20):
        if got:
            break
        server.handle_request()
    if "code" not in got:
        sys.exit("O Spotify não autorizou: " + got.get("error", "sem resposta"))
    body = urllib.parse.urlencode({"grant_type": "authorization_code", "code": got["code"], "redirect_uri": REDIRECT,
                                   "client_id": client, "code_verifier": verifier}).encode()
    # python.org's Python on macOS comes without certificates: the system's own are used there.
    tls = ssl.create_default_context(cafile="/etc/ssl/cert.pem" if os.path.exists("/etc/ssl/cert.pem") else None)
    with urllib.request.urlopen(urllib.request.Request("https://accounts.spotify.com/api/token", body), timeout=20, context=tls) as r:
        token = json.load(r)["refresh_token"]
    if re.search(r"^\s*spotify_refresh_token\s*=.*$", text, re.M):
        text = re.sub(r"^\s*spotify_refresh_token\s*=.*$", "spotify_refresh_token=" + token, text, flags=re.M)
    else:
        text = text.rstrip("\n") + "\nspotify_refresh_token=" + token + "\n"
    with open(CONFIG, "w", encoding="utf-8") as f:
        f.write(text)
    os.chmod(CONFIG, 0o600)
    print("Conta ligada. Agora gere o app de novo: ./build.sh")


main()
