# TerKlipCut AI Bridge / Gateway

Server ringan (zero dependency, Node.js 18+) untuk menghubungkan panel **TerKlipCut AI** di APK Android ke:
1. **Codex CLI lokal** (`PROVIDER=codex`) — untuk testing development pribadi gratis tanpa API key.
2. **Gemini API** (`PROVIDER=gemini`) — untuk deploy ke VPS / server produksi.
3. **OpenRouter** (`PROVIDER=openrouter`) — untuk AI Gateway multi-model di VPS / produksi.

## Cara Jalankan (Testing Lokal dengan Codex CLI)

```bash
node dev-bridge/server.mjs
```

Lalu hubungkan HP Android kamu:
- **Via kabel USB (paling stabil):**
  ```bash
  adb reverse tcp:8787 tcp:8787
  ```
  Di APK TerKlipCut → **Pengaturan AI** → pilih **Server / Bridge** → isi URL `http://127.0.0.1:8787/api/chat`.
- **Via WiFi satu jaringan:**
  Isi URL `http://<IP-LAPTOP>:8787/api/chat` (IP ditampilkan otomatis saat server dijalankan).

## Mode Produksi (VPS / OpenRouter)

```bash
PROVIDER=openrouter OPENROUTER_API_KEY=sk-or-... BRIDGE_TOKEN=rahasia PORT=8787 node dev-bridge/server.mjs
```
