# Unified API Interface

<!-- 版本信息 -->
> **Doc Version**: 2.1.0  
> **Last Updated**: 2026-09-13  
> **Main change**: v3.1 dual entry surfaces (`/v1` OpenAI-native + `/api/v1` console) and auth conventions  
> **Git Commit**: 61384b4a  
> **Author**: Lincoln
<!-- /版本信息 -->



## Important changes (v2.0.0)

### DTO restructuring

To make the API easier to maintain and extend, the request DTOs were restructured:

**Before**: every parameter sat at the same level, which bloated the parameter dictionary (`ChatDTO` had 56 fields).

**After**:
- **Core fields**: only required and commonly used parameters (`ChatDTO` has 11).
- **Extension options**: adapter-specific parameters moved into the `options` object (`ChatDTO` has 29).

**Benefits**:
- Core parameters stay clear and quick to learn.
- Extension parameters are used on demand and do not affect simple scenarios.
- Backwards compatible: existing requests remain valid.
- New parameters are easy to add later.

**Example**:
```json
{
  "model": "qwen3:4b",
  "messages": [{"role": "user", "content": "hello"}],
  "temperature": 0.7,
  "options": {
    "repeat_penalty": 1.1,
    "seed": 42
  }
}
```

> **Note**: the field counts above are the v2.0.0 snapshot; the current field definition lives in
> `src/main/java/org/unreal/modelrouter/common/dto/ChatDTO.java`.


JAiRouter provides a unified API interface compatible with OpenAI format, supporting multiple AI model services. The OpenAI-compatible surface lives under `/v1`; TTS / STT / image endpoints are exposed **only on the console surface** `/api/v1/**` (see the table below).

## Two entry surfaces (since v3.1)

| Surface | Path | Response shape | Intended use |
|---|---|---|---|
| **OpenAI-native** | `/v1/**` | Non-streaming: **raw JSON** (`{id, object:"chat.completion", choices, usage}`); streaming: **native SSE** (`data: {...}` separated by `\n\n`) | Point OpenAI SDK / LangChain / LlamaIndex at `base_url=http://<host>:8080/v1` |
| **Console** | `/api/v1/**` | Wrapped in `RouterResponse` (`{success, message, data}`) | Web console / AI playground internal calls; **not advertised as OpenAI-compatible** |

**Authentication**

- Gateway credential: `X-API-Key: <API key created in the console>`, or `X-Jairouter-Token: <JWT>`.
- The `Authorization` header is **forwarded to the downstream AI service**; **instance-level `headers` take precedence** — so the downstream key can live only on the instance (`headers: {Authorization: "Bearer <downstream-key>"}`) with no client-side duplication.
- Service permission: the API key must carry the matching service role (`CHAT` / `EMBEDDING` / `RERANK`, or `ADMIN`).
- Missing credentials → `401`; insufficient permission → `403`; quota exceeded → `429` (with `Retry-After` and `X-Quota-*`).

> **Changed in v3.1**: `/v1/**` used to be forwarded to `/api/v1/**` by a path-rewrite filter that lost the request body (always `400 Failed to read HTTP message`). It is now served natively by `OpenAiNativeController`, so `/v1` genuinely works as an OpenAI SDK `base_url`.

## Chat Completion Interface

### `POST /v1/chat/completions`

Handles chat completion requests, supporting both streaming and non-streaming responses.

#### Request Parameters

```json
{
  "model": "gpt-3.5-turbo",
  "messages": [
    {
      "role": "system",
      "content": "You are a helpful assistant."
    },
    {
      "role": "user", 
      "content": "Hello!"
    }
  ],
  "stream": false,
  "max_tokens": 1000,
  "temperature": 0.7,
  "top_p": 1.0,
  "top_k": 50,
  "frequency_penalty": 0.0,
  "presence_penalty": 0.0,
  "stop": null,
  "user": "user-123"
}
```

#### Parameter Description

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `model` | string | Yes | The name of the model to use |
| `messages` | array | Yes | List of conversation messages |
| `stream` | boolean | No | Whether to enable streaming response, default is false |
| `max_tokens` | integer | No | Maximum number of tokens to generate |
| `temperature` | number | No | Sampling temperature between 0-2, default is 1 |
| `top_p` | number | No | Nucleus sampling parameter between 0-1, default is 1 |
| `top_k` | integer | No | Top-K sampling parameter |
| `frequency_penalty` | number | No | Frequency penalty between -2 to 2, default is 0 |
| `presence_penalty` | number | No | Presence penalty between -2 to 2, default is 0 |
| `stop` | string/array | No | Stop sequences |
| `user` | string | No | User identifier |

#### Message Format

```json
{
  "role": "user|assistant|system",
  "content": "Message content",
  "name": "Optional sender name"
}
```

#### Image Input

Under `/v1/chat/completions`, `messages[].content` may be an array of content parts. Images use OpenAI-compatible
`image_url` parts and are allowed only in `user` messages:

```json
{
  "role": "user",
  "content": [
    {"type": "text", "text": "Compare these two images"},
    {"type": "image_url", "image_url": {"url": "data:image/png;base64,iVBORw0KGgo..."}},
    {"type": "image_url", "image_url": {"url": "https://example.com/cat.jpg?sign=..."}}
  ]
}
```

- The URL must be either `data:<media-type>;base64,<payload>` or an absolute `http(s)` URL. The gateway does not download remote images and forwards the URL as supplied; `detail`, when present, must be a string.
- Data URLs accept only `image/png`, `image/jpeg`, `image/webp` and `image/gif`, and the payload must be valid Base64. Multiple images and text parts keep their original order on the upstream wire.
- The default standard JSON request body limit is **10 MiB**; an oversized body returns **413**, and a malformed content part returns **400**. Image resizing or vision token counting is the upstream model's responsibility.
- Routing automatically requires `VISION` for a chat request containing images: the selected adapter must support image input and the instance's `capability.vision` must not be `false` (or excluded by `unknown-policy`). If no eligible instance remains, the request returns **503**. See [routing rules](../configuration/routing-rules.md#vision-capability-routing).
- Image-bearing requests bypass semantic caching completely (neither read nor write); exact caching still requires the same request key. Quota estimation reserves 85 tokens per image, while actual usage and cost follow the upstream `usage`, as explained in [cost accounting and reconciliation](../monitoring/cost-accounting.md).
- Gateway-generated error text and call-history records replace image locations with fixed placeholders and never record Base64 or URL query strings; see [data sanitization](../security/data-sanitization.md#image-input-placeholders).

**Anthropic-compatible entry**: `POST /v1/messages` also accepts `type: "image"` parts in `user` messages. The
gateway converts them to the same OpenAI-compatible `image_url` wire form and preserves image/text order. `source.type`
supports only `base64` (`media_type` must be one of the four types above and `data` valid Base64) or `url` (an absolute
`http(s)` URL). `file` sources, assistant images and images inside `tool_result` are not supported; invalid or unsupported parts return **400**. Routing and estimation boundaries match the OpenAI entry.

#### Response Format

**Non-streaming Response:**

```json
{
  "id": "chatcmpl-123",
  "object": "chat.completion",
  "created": 1677652288,
  "model": "gpt-3.5-turbo",
  "choices": [
    {
      "index": 0,
      "message": {
        "role": "assistant",
        "content": "Hello! I am an AI assistant, happy to serve you."
      },
      "finish_reason": "stop"
    }
  ],
  "usage": {
    "prompt_tokens": 20,
    "completion_tokens": 15,
    "total_tokens": 35
  },
  "system_fingerprint": "fp_44709d6fcb"
}
```

**Streaming Response:**

```json
data: {"id":"chatcmpl-123","object":"chat.completion.chunk","created":1677652288,"model":"gpt-3.5-turbo","choices":[{"index":0,"delta":{"role":"assistant","content":"Hello"},"finish_reason":null}]}

data: {"id":"chatcmpl-123","object":"chat.completion.chunk","created":1677652288,"model":"gpt-3.5-turbo","choices":[{"index":0,"delta":{"content":"!"},"finish_reason":null}]}

data: {"id":"chatcmpl-123","object":"chat.completion.chunk","created":1677652288,"model":"gpt-3.5-turbo","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

data: [DONE]
```

## Text Embedding Interface

### `POST /v1/embeddings`

Converts text into vector representations for semantic search, similarity calculations, and other tasks.

#### Request Parameters

```json
{
  "model": "text-embedding-ada-002",
  "input": "Text content to embed",
  "encoding_format": "float",
  "dimensions": 1536,
  "user": "user-123"
}
```

#### Parameter Description

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `model` | string | Yes | Embedding model name |
| `input` | string/array | Yes | Text to embed, can be a string or array of strings |
| `encoding_format` | string | No | Encoding format, supports "float" or "base64" |
| `dimensions` | integer | No | Output vector dimensions |
| `user` | string | No | User identifier |

#### Response Format

```json
{
  "object": "list",
  "data": [
    {
      "object": "embedding",
      "embedding": [0.0023064255, -0.009327292, ...],
      "index": 0
    }
  ],
  "model": "text-embedding-ada-002",
  "usage": {
    "prompt_tokens": 8,
    "total_tokens": 8
  }
}
```

## Reranking Interface

### `POST /v1/rerank`

Reorders document lists based on relevance to a query.

#### Request Parameters

```json
{
  "model": "rerank-multilingual-v2.0",
  "query": "What is artificial intelligence?",
  "documents": [
    "Artificial intelligence is a branch of computer science",
    "Machine learning is a subfield of artificial intelligence",
    "Deep learning uses neural networks"
  ],
  "top_n": 3,
  "return_documents": true
}
```

#### Parameter Description

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `model` | string | Yes | Reranking model name |
| `query` | string | Yes | Query text |
| `documents` | array | Yes | List of documents to rank |
| `top_n` | integer | No | Number of documents to return |
| `return_documents` | boolean | No | Whether to return document content |

#### Response Format

```json
{
  "id": "rerank-123",
  "results": [
    {
      "index": 0,
      "score": 0.95,
      "document": "Artificial intelligence is a branch of computer science"
    },
    {
      "index": 1,
      "score": 0.87,
      "document": "Machine learning is a subfield of artificial intelligence"
    }
  ],
  "model": "rerank-multilingual-v2.0",
  "usage": {
    "total_tokens": 25
  }
}
```

## Text-to-Speech Interface

### `POST /api/v1/audio/speech`

> **Console surface only.** The `/v1` surface registers just `GET /v1/models`, `POST /v1/chat/completions`, `POST /v1/embeddings` and `POST /v1/rerank` — there is no `/v1/...` mapping for this endpoint.

Converts text into speech audio files.

#### Request Parameters

```json
{
  "model": "tts-1",
  "input": "Hello, this is a test voice.",
  "voice": "alloy",
  "response_format": "mp3",
  "speed": 1.0
}
```

#### Parameter Description

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `model` | string | Yes | TTS model name |
| `input` | string | Yes | Text to convert |
| `voice` | string | Yes | Voice type |
| `response_format` | string | No | Audio format, default is mp3 |
| `speed` | number | No | Speech speed between 0.25-4.0, default is 1.0 |

#### Response Format

Returns binary data of the audio file with Content-Type set according to `response_format`.

## Speech-to-Text Interface

### `POST /api/v1/audio/transcriptions`

> **Console surface only.** The `/v1` surface registers just `GET /v1/models`, `POST /v1/chat/completions`, `POST /v1/embeddings` and `POST /v1/rerank` — there is no `/v1/...` mapping for this endpoint.

Converts audio files into text.

#### Request Parameters

Using `multipart/form-data` format:

```
file: (audio file)
model: whisper-1
language: zh
prompt: (optional prompt)
responseFormat: json
temperature: 0
```

#### Parameter Description

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `file` | file | Yes | Audio file |
| `model` | string | Yes | STT model name |
| `language` | string | No | Audio language code |
| `responseFormat` | string | No | Response format, default is json |
| `temperature` | number | No | Sampling temperature |

#### Response Format

```json
{
  "text": "Transcribed text content"
}
```

## Image Generation Interface

### `POST /api/v1/images/generations`

> **Console surface only.** The `/v1` surface registers just `GET /v1/models`, `POST /v1/chat/completions`, `POST /v1/embeddings` and `POST /v1/rerank` — there is no `/v1/...` mapping for this endpoint.

Generates images based on text descriptions.

#### Request Parameters

```json
{
  "model": "dall-e-3",
  "prompt": "A cute little cat playing in a garden",
  "n": 1,
  "size": "1024x1024",
  "quality": "standard",
  "response_format": "url",
  "style": "vivid",
  "user": "user-123"
}
```

#### Parameter Description

| Parameter | Type | Required | Description |
|-----------|------|----------|-------------|
| `model` | string | Yes | Image generation model name |
| `prompt` | string | Yes | Image description text |
| `n` | integer | No | Number of images to generate, default is 1 |
| `size` | string | No | Image dimensions, default is 1024x1024 |
| `quality` | string | No | Image quality, standard or hd |
| `response_format` | string | No | Response format, url or b64_json |
| `style` | string | No | Image style, vivid or natural |
| `user` | string | No | User identifier |

#### Response Format

```json
{
  "created": 1677652288,
  "data": [
    {
      "url": "https://example.com/image.png",
      "revised_prompt": "Revised prompt"
    }
  ]
}
```

## Image Editing Interface

### `POST /api/v1/images/edits`

> **Console surface only.** The `/v1` surface registers just `GET /v1/models`, `POST /v1/chat/completions`, `POST /v1/embeddings` and `POST /v1/rerank` — there is no `/v1/...` mapping for this endpoint.

Edits existing images.

#### Request Parameters

A **`multipart/form-data`** request (since v3.5.2, `consumes = MediaType.MULTIPART_FORM_DATA_VALUE`). Images and the mask are file parts; every other field is a text part:

| Part | Type | Required | Notes |
|------|------|----------|-------|
| `image` / `image[]` | file | yes (at least one) | Image(s) to edit. Use `image` for a single image and `image[]` for several; both may be present and the server merges them |
| `mask` | file | no | Mask image |
| `model` | text | no | Model name (selects the routed instance) |
| `prompt` | text | no | Edit instruction |
| `background` · `input_fidelity` · `output_format` · `quality` · `response_format` · `size` · `user` | text | no | Forwarded to the upstream as-is |
| `n` · `output_compression` · `partial_images` | text (integer) | no | A non-integer value returns 400 |
| `stream` | text (boolean) | no | `true` / `false` |

> A missing `image` / `image[]` part returns 400 (`ServerWebInputException`). File parts are read into in-memory resources before forwarding; the filename is preserved.

```bash
curl -X POST http://localhost:8080/api/v1/images/edits \
  -H "X-Jairouter-Token: $TOKEN" \
  -F "model=gpt-image-1" \
  -F "prompt=add a hat" \
  -F "image[]=@body-lotion.png" \
  -F "mask=@mask.png" \
  -F "size=1024x1024"
```

> Contrast with `/api/v1/audio/transcriptions`, which is also `multipart/form-data` but names its file part `file` and its option part `responseFormat` (camelCase). Image editing follows the OpenAI contract with `image[]` and `response_format`.

#### Response Format

```json
{
  "created": 1677652288,
  "data": [
    {
      "url": "https://example.com/edited-image.png"
    }
  ]
}
```

## Error Handling

### Error Response Format

```json
{
  "error": {
    "message": "Invalid request: missing required parameter 'model'",
    "type": "invalid_request_error",
    "code": "INVALID_REQUEST"
  }
}
```

### Common Error Types

| Error Type | Description |
|------------|-------------|
| `invalid_request_error` | 400 / 422 / other 4xx — request parameter error |
| `authentication_error` | 401 — authentication failed |
| `permission_error` | 403 — insufficient permissions |
| `not_found_error` | 404 — resource not found |
| `rate_limit_error` | 429 — rate limit / quota exceeded |
| `api_error` | every 5xx (including 503) — gateway or downstream internal error |

> These are the only values the gateway emits (`V1ErrorBodyMapper#errorTypeOf`); `overloaded_error` is never produced. This OpenAI-shaped body applies to `/v1/**`; `/api/**` normally keeps the `RouterResponse` shape (`success` / `message` / `data` / `errorCode` / `timestamp`) instead — **except when the response is written by the authentication filter** (401 for a missing/invalid credential, 429 `RATE_LIMITED_API_KEY`), which emits this same `{"error":{"message","type","code"}}` shape on `/api/**` too. See [Error Codes](error-codes.md) for the full exception list.

## Usage Examples

### cURL Examples

```bash
# Chat Completion
curl -X POST "http://localhost:8080/v1/chat/completions" \
  -H "Content-Type: application/json" \
  -H "X-API-Key: your-api-key" \
  -d '{
    "model": "gpt-3.5-turbo",
    "messages": [
      {"role": "user", "content": "Hello!"}
    ]
  }'

# Text Embedding
curl -X POST "http://localhost:8080/v1/embeddings" \
  -H "Content-Type: application/json" \
  -H "X-API-Key: your-api-key" \
  -d '{
    "model": "text-embedding-ada-002",
    "input": "Text to embed"
  }'
```

### Python Examples

```python
import requests

# Configuration
base_url = "http://localhost:8080"
api_key = "your-api-key"
headers = {
    "Content-Type": "application/json",
    "X-API-Key": api_key
}

# Chat Completion
response = requests.post(
    f"{base_url}/v1/chat/completions",
    headers=headers,
    json={
        "model": "gpt-3.5-turbo",
        "messages": [
            {"role": "user", "content": "Hello!"}
        ]
    }
)
print(response.json())

# Text Embedding
response = requests.post(
    f"{base_url}/v1/embeddings",
    headers=headers,
    json={
        "model": "text-embedding-ada-002",
        "input": "Text to embed"
    }
)
print(response.json())
```

### JavaScript Examples

```javascript
const baseUrl = 'http://localhost:8080';
const apiKey = 'your-api-key';

// Chat Completion
async function chatCompletion() {
  const response = await fetch(`${baseUrl}/v1/chat/completions`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-API-Key': apiKey
    },
    body: JSON.stringify({
      model: 'gpt-3.5-turbo',
      messages: [
        { role: 'user', content: 'Hello!' }
      ]
    })
  });
  
  const data = await response.json();
  console.log(data);
}

// Text Embedding
async function embedding() {
  const response = await fetch(`${baseUrl}/v1/embeddings`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-API-Key': apiKey
    },
    body: JSON.stringify({
      model: 'text-embedding-ada-002',
      input: 'Text to embed'
    })
  });
  
  const data = await response.json();
  console.log(data);
}
```
