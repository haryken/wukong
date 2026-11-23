# AI giao tiếp đa backend (WireOS-style)

Trên Self-Control `:8080` → **Cài đặt bot → AI giao tiếp**.

## Backends

| ID | Tên | Ghi chú |
|---|---|---|
| `xiaozhi` | Xiaozhi | Mặc định — Opus WS/MQTT như cũ |
| `pipeline` | Tự chọn AI | STT → LLM → TTS (OpenAI-compatible / Groq / Gemini TTS) |
| `gemini` | Gemini Live | BidiGenerateContent WS, PCM 16 kHz |
| `openai` | OpenAI Realtime | Realtime WS, PCM 24 kHz |
| `grok` | Grok Voice | xAI Realtime-compatible |
| `off` | Tắt AI | Chỉ wake local (tương đương Vosk/off) |

## API

- `GET /api/ai_backend` — trạng thái + config (key đã mask)
- `POST /api/ai_backend` — `{ "backend": "openai", "api_key": "sk-…", … }` rồi hot-swap session

## Code

- `directai/AiBackend*.kt`, `DirectAiSessionManager.kt`, `PipelineHttp.kt`, `OffAiSessionManager.kt`
- `DemoSpeech.createVoiceSession()` chọn backend
- `DemoRecognizer` dùng `XiaozhiSessionApi`

## Self-Control tools

Direct AI dùng cùng bộ tool MCP như Xiaozhi (`XiaozhiMcpResponder.listTools` /
`executeToolCall`): `self.otto.*`, camera, nhạc, QR, unit, summarize game…

- OpenAI / Grok: Realtime `tools` (tên `self__otto__sit`)
- Gemini Live: `functionDeclarations`
- Pipeline: Chat Completions `tools` + vòng tool

## Giới hạn

- Pipeline Edge TTS chưa có; dùng `openai` hoặc `gemini` TTS.
- Cần rebuild/cài APK rồi mở `:8080` để dùng.
