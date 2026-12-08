#!/usr/bin/env node
// SPDX-License-Identifier: AGPL-3.0-or-later
// TerKlipCut AI Bridge Server
// Supports:
//   - PROVIDER=agy         (local dev testing via Antigravity CLI `agy -p`, Rp 0 API cost)
//   - PROVIDER=codex       (local dev testing via Codex CLI, Rp 0 API cost)
//   - PROVIDER=gemini      (Google Gemini API via GEMINI_API_KEY)
//   - PROVIDER=openrouter  (OpenRouter Gateway via OPENROUTER_API_KEY)

import http from "node:http";
import os from "node:os";
import { spawn } from "node:child_process";

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || "0.0.0.0";
const PROVIDER = (process.env.PROVIDER || "codex").toLowerCase();
const AUTH_TOKEN = process.env.BRIDGE_TOKEN || "";

function extractJsonObject(raw) {
  const trimmed = (raw || "").trim();
  if (trimmed.startsWith("{") && trimmed.endsWith("}")) return JSON.parse(trimmed);
  const fenced = trimmed.match(/```(?:json)?\s*(\{[\s\S]*?\})\s*```/);
  if (fenced) return JSON.parse(fenced[1]);
  const start = trimmed.indexOf("{");
  const end = trimmed.lastIndexOf("}");
  if (start >= 0 && end > start) return JSON.parse(trimmed.slice(start, end + 1));
  throw new Error(`Respons AI bukan JSON valid: ${trimmed.slice(0, 200)}`);
}

function buildCombinedPrompt({ systemPrompt, history, project, prompt }) {
  const histLines = (history || [])
    .slice(-6)
    .map((m) => `${m.role === "assistant" ? "ASSISTANT" : "USER"}: ${m.text}`)
    .join("\n");
  return [
    systemPrompt || "Return valid JSON: {\"reply\": \"...\", \"commands\": []}",
    histLines ? `\nCONVERSATION_HISTORY:\n${histLines}` : "",
    `\nCURRENT_TIMELINE_JSON:\n${JSON.stringify(project || {})}`,
    `\nUSER_REQUEST:\n${prompt}`,
    `\nIMPORTANT: Reply with ONLY the raw JSON object {"reply": "...", "commands": [...]} and no extra text.`,
  ].join("\n");
}

function runAgyCli(fullPrompt) {
  return new Promise((resolve, reject) => {
    const agyBin = process.env.AGY_BIN || "agy";
    const effort = process.env.AGY_EFFORT || "low";
    const timeout = process.env.AGY_TIMEOUT || "60s";
    const args = ["--disable-slash-commands", "--effort", effort, "--print-timeout", timeout];
    if (process.env.AGY_MODEL) args.push("--model", process.env.AGY_MODEL);
    args.push("-p", fullPrompt);

    const child = spawn(agyBin, args, {
      cwd: os.tmpdir(),
      stdio: ["ignore", "pipe", "pipe"],
      env: process.env,
    });
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (d) => (stdout += d.toString()));
    child.stderr.on("data", (d) => (stderr += d.toString()));
    child.on("error", (err) => reject(new Error(`Gagal menjalankan agy CLI: ${err.message}`)));
    child.on("close", (code) => {
      if (code !== 0 && !stdout.trim()) {
        return reject(new Error(`agy exited ${code}: ${(stderr || stdout).slice(0, 300)}`));
      }
      try {
        resolve(extractJsonObject(stdout));
      } catch (err) {
        reject(new Error(`${err.message}\nSTDERR: ${stderr.slice(0, 200)}`));
      }
    });
  });
}

function runCodexCli(fullPrompt) {
  return new Promise((resolve, reject) => {
    const codexBin = process.env.CODEX_BIN || "codex";
    const child = spawn(codexBin, ["exec", "--skip-git-repo-check", "-"], {
      cwd: os.tmpdir(),
      stdio: ["pipe", "pipe", "pipe"],
      env: process.env,
    });
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (d) => (stdout += d.toString()));
    child.stderr.on("data", (d) => (stderr += d.toString()));
    child.on("error", (err) => reject(new Error(`Gagal menjalankan codex CLI: ${err.message}`)));
    child.on("close", (code) => {
      if (code !== 0 && !stdout.trim()) {
        return reject(new Error(`codex exited ${code}: ${stderr.slice(0, 300)}`));
      }
      try {
        resolve(extractJsonObject(stdout));
      } catch (err) {
        reject(new Error(`${err.message}\nSTDERR: ${stderr.slice(0, 200)}`));
      }
    });
    child.stdin.write(fullPrompt);
    child.stdin.end();
  });
}

async function runGeminiApi({ systemPrompt, history, project, prompt }) {
  const apiKey = process.env.GEMINI_API_KEY;
  if (!apiKey) throw new Error("GEMINI_API_KEY belum diset.");
  const model = process.env.GEMINI_MODEL || "gemini-2.5-flash";
  const url = `https://generativelanguage.googleapis.com/v1beta/models/${model}:generateContent?key=${apiKey}`;

  const contents = (history || []).slice(-6).map((m) => ({
    role: m.role === "assistant" ? "model" : "user",
    parts: [{ text: m.text }],
  }));
  contents.push({
    role: "user",
    parts: [{ text: `CURRENT_TIMELINE_JSON:\n${JSON.stringify(project || {})}\n\nUSER_REQUEST:\n${prompt}` }],
  });

  const res = await fetch(url, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      system_instruction: { parts: [{ text: systemPrompt || "" }] },
      contents,
      generationConfig: { temperature: 0.2, responseMimeType: "application/json" },
    }),
  });
  const data = await res.json();
  if (!res.ok) throw new Error(data?.error?.message || `Gemini HTTP ${res.status}`);
  const text = data?.candidates?.[0]?.content?.parts?.[0]?.text || "";
  return extractJsonObject(text);
}

async function runOpenRouterApi({ systemPrompt, history, project, prompt }) {
  const apiKey = process.env.OPENROUTER_API_KEY;
  if (!apiKey) throw new Error("OPENROUTER_API_KEY belum diset.");
  const model = process.env.OPENROUTER_MODEL || "google/gemini-2.5-flash";
  const messages = [
    { role: "system", content: systemPrompt || "" },
    ...(history || []).slice(-6).map((m) => ({ role: m.role, content: m.text })),
    {
      role: "user",
      content: `CURRENT_TIMELINE_JSON:\n${JSON.stringify(project || {})}\n\nUSER_REQUEST:\n${prompt}`,
    },
  ];
  const res = await fetch("https://openrouter.ai/api/v1/chat/completions", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${apiKey}`,
      "HTTP-Referer": "https://github.com/ternakrejeki/TerKlipCut",
      "X-Title": "TerKlipCut AI Gateway",
    },
    body: JSON.stringify({
      model,
      temperature: 0.2,
      response_format: { type: "json_object" },
      messages,
    }),
  });
  const data = await res.json();
  if (!res.ok) throw new Error(data?.error?.message || `OpenRouter HTTP ${res.status}`);
  const text = data?.choices?.[0]?.message?.content || "";
  return extractJsonObject(text);
}

function sendJson(res, status, payload) {
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Headers": "Content-Type, Authorization",
    "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  });
  res.end(JSON.stringify(payload));
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    let raw = "";
    req.on("data", (chunk) => {
      raw += chunk;
      if (raw.length > 2 * 1024 * 1024) reject(new Error("Payload too large"));
    });
    req.on("end", () => {
      try {
        resolve(raw ? JSON.parse(raw) : {});
      } catch (e) {
        reject(new Error("Invalid JSON body"));
      }
    });
    req.on("error", reject);
  });
}

const server = http.createServer(async (req, res) => {
  if (req.method === "OPTIONS") return sendJson(res, 200, { ok: true });
  if (req.method === "GET" && req.url === "/health") {
    return sendJson(res, 200, { ok: true, app: "TerKlipCut AI Bridge", provider: PROVIDER });
  }
  if (req.method === "POST" && req.url === "/api/chat") {
    if (AUTH_TOKEN) {
      const auth = req.headers.authorization || "";
      if (auth !== `Bearer ${AUTH_TOKEN}`) return sendJson(res, 401, { error: "Unauthorized" });
    }
    try {
      const body = await readBody(req);
      const started = Date.now();
      console.log(`[${new Date().toISOString()}] [${PROVIDER}] prompt="${(body.prompt || "").slice(0, 80)}"`);
      let plan;
      if (PROVIDER === "gemini") plan = await runGeminiApi(body);
      else if (PROVIDER === "openrouter") plan = await runOpenRouterApi(body);
      else if (PROVIDER === "agy") plan = await runAgyCli(buildCombinedPrompt(body));
      else plan = await runCodexCli(buildCombinedPrompt(body));

      const normalized = {
        reply: typeof plan.reply === "string" && plan.reply ? plan.reply : "Edit diterapkan.",
        commands: Array.isArray(plan.commands) ? plan.commands : [],
      };
      console.log(`  -> ${normalized.commands.length} command(s) in ${Date.now() - started}ms`);
      return sendJson(res, 200, normalized);
    } catch (err) {
      console.error("  -> ERROR:", err.message);
      return sendJson(res, 500, { error: err.message });
    }
  }
  return sendJson(res, 404, { error: "Not found" });
});

function getLanIps() {
  const ips = [];
  for (const ifaces of Object.values(os.networkInterfaces())) {
    for (const iface of ifaces || []) {
      if (iface.family === "IPv4" && !iface.internal) ips.push(iface.address);
    }
  }
  return ips;
}

server.listen(PORT, HOST, () => {
  console.log(`\nTerKlipCut AI Bridge aktif (provider: ${PROVIDER})`);
  console.log(`- Local / USB (adb reverse tcp:${PORT} tcp:${PORT}): http://127.0.0.1:${PORT}/api/chat`);
  for (const ip of getLanIps()) {
    console.log(`- WiFi LAN: http://${ip}:${PORT}/api/chat`);
  }
  console.log("");
});
