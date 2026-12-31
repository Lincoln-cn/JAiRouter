# OpenAPI Specification Document

<!-- 版本信息 -->
> **Doc Version**: 1.1.0  
> **Last Updated**: 2027-01-01  
> **Author**: Lincoln
<!-- /版本信息 -->

JAiRouter uses SpringDoc OpenAPI 3 to generate an OpenAPI specification from controller and model annotations and exposes Swagger UI for local API exploration.

## Entry Points

After starting with the `dev` profile, the default endpoints are:

| Entry | URL | Purpose |
|-------|-----|---------|
| Swagger UI | `http://localhost:8080/swagger-ui.html` | Browse operations and parameters interactively |
| OpenAPI JSON | `http://localhost:8080/v3/api-docs` | Client generation, API review, and automated imports |
| OpenAPI YAML | `http://localhost:8080/v3/api-docs.yaml` | Toolchains that prefer YAML |

> **Public access is disabled by default.** `jairouter.security.docs-public` defaults to `false`; with the default configuration, unauthenticated requests to all three endpoints above returned `401` in our check. Authenticate through the console flow, or use a trusted local debugging client with an authorized management credential.
>
> For local development only, `--jairouter.security.docs-public=true` or `jairouter.security.docs-public: true` permits anonymous reads. This exposes route, parameter, and model structure; do not enable it directly on a public production deployment.

## What Is Generated

The following sample was observed on 2027-01-01 from `/v3/api-docs` on the v3.12 code baseline using the `dev` profile and `jairouter.security.docs-public=true`:

- `openapi` is **3.1.0**; the default `info.title` is `OpenAPI definition`, and `info.version` is `v0`.
- **348** paths, **402** operations, and **323** schemas; the JSON is about 292 KB.
- Operations by method: GET 209, POST 119, PUT 43, DELETE 28, PATCH 3.
- `servers` is derived from the request and was `http://127.0.0.1:18084` in this sample; check the actual public entry when using a reverse proxy.
- The response currently declares no `securitySchemes`, so Swagger UI has no **Authorize** control that injects credentials automatically.

Paths, tags, and schemas evolve with controllers, configuration switches, and API changes. Treat these counts as a version snapshot, not a permanent contract. To inspect the current instance, export the document and count its contents:

```bash
TOKEN='<administrator-token>'
curl -sS -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/v3/api-docs -o openapi.json
python -c "import json; d=json.load(open('openapi.json', encoding='utf-8')); ops=[(p,m.upper()) for p,v in d['paths'].items() for m in v if m.lower() in {'get','post','put','delete','patch','head','options','trace'}]; print(d.get('openapi'), len(d['paths']), len(ops), len(d.get('components',{}).get('schemas',{})))"
```

With the default security configuration, obtain a valid token through an authorized console login or script first. A request without credentials returns `401`, so the specification cannot be exported that way.

## SpringDoc Configuration

The development configuration in `src/main/resources/application-dev.yml` is:

```yaml
springdoc:
  swagger-ui:
    path: /swagger-ui.html
    tags-sorter: alpha
    operations-sorter: method
  api-docs:
    path: /v3/api-docs
  packages-to-scan: org.unreal.modelrouter
  show-actuator: true
  cache:
    disabled: true
```

`packages-to-scan` must name an existing parent package containing controllers. If it mistakenly points to an empty package, the document can return `200` with no paths, and Swagger UI shows no operations.

## API Coverage

The specification covers the main HTTP surfaces, not just model-call protocols:

| Path prefix | Representative content |
|-------------|------------------------|
| `/v1/**` | Native model protocols such as OpenAI-compatible chat, models, embeddings, rerank, Anthropic messages, images, and audio |
| `/api/v1/**` | Versioned APIs used by the console |
| `/api/config/**` | Provider, instance, routing, policy, and related configuration |
| `/api/monitoring/**`, `/api/tracing/**` | Monitoring, tracing, and operational visibility |
| `/api/security/**`, `/api/auth/**` | Security, audit, and authentication management |
| `/api/call-history/**`, `/api/model-stats/**` | Call records and model statistics |
| `/api/state-persistence/**`, `/api/exceptions/**` | State persistence and exception queries |
| `/api/loadbalancer/**`, `/api/rate-limiter/**`, `/api/token-usage/**` | Load balancing, rate limiting, and usage |
| `/api/models/**`, `/api/services/**`, `/api/cluster/**`, `/api/dashboard/**`, `/api/health-status/**` | Models, services, cluster, dashboard, and health |
| `/actuator/**` | Actuator health and metrics endpoints, included when `show-actuator: true` |

In this version, the sampled top-level `tags` contain more than forty entries. Some are explicit groups such as `统一模型接口`, `OpenAI 原生接口`, `Anthropic 原生接口`, and `API Key Management`; others fall back to controller class names. Use the exported specification as the source of truth for the current groups rather than assuming a fixed tag count.

## Using the Specification

- **Browse operations:** open Swagger UI in a local development setup. With default security, a direct unauthenticated request receives `401`; public mode is for local development only.
- **Call protected APIs:** the generated document declares no security schemes, and Swagger UI's **Try it out** does not automatically attach JAiRouter credentials. Prefer `curl`, Postman, Insomnia, or generated clients, adding `X-Jairouter-Token` or `Authorization` and other headers required by the endpoint.
- **Generate clients:** export `openapi.json` first, then use OpenAPI Generator or another compatible tool. Before using generated code, check that `servers`, paths, and credential headers match your deployment.
- **Review API changes:** after changing a controller or DTO, export the document again and compare paths, methods, required fields, and response schemas. Do not treat a reachable UI as evidence that the API surface is complete.

## Troubleshooting

| Symptom | What to check |
|---------|---------------|
| `/swagger-ui.html` or `/v3/api-docs` returns `401` | `docs-public=false` is the default; authenticate first, or allow anonymous access only for local development |
| Swagger UI opens but has no operations | Check whether `springdoc.api-docs.packages-to-scan` covers the real controllers and whether the active profile loads the SpringDoc configuration |
| Old endpoints or fields appear | Development configuration disables SpringDoc caching; confirm you hit the current instance and rebuild or restart before refreshing or exporting again |
| `servers` is not the public hostname | It is request-derived; configure gateway prefixes and forwarded headers, or adjust the server entry after export |
| No Authorize button and online calls return `401`/`403` | The generated document currently declares no `securitySchemes`; send credentials through your client instead of relying on UI authorization |
| The security policy rejects an API call | `/api/**` and console APIs are protected by authentication and permission rules. Confirm that the credential and role carry the required permission; do not use `docs-public` to bypass business authorization |

To debug SpringDoc generation locally, temporarily enable:

```yaml
logging:
  level:
    org.springdoc: DEBUG
```

## Related Links

- [SpringDoc OpenAPI Documentation](https://springdoc.org/)
- [OpenAPI Specification](https://spec.openapis.org/oas/v3.1.0)
- [Swagger UI Documentation](https://swagger.io/tools/swagger-ui/)
- [OpenAPI Generator](https://openapi-generator.tech/)
