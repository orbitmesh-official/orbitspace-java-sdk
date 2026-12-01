# OrbitSpace Java SDK

Java 17+ REST/SSE client for product backends. Maven coordinates:
`dev.orbitspace:orbitspace-sdk:0.2.0`.

Stable packages are distributed through Maven Central. The publication workflow
verifies public package bytes before declaring a release complete. A source tag
can appear before registry propagation finishes; check the registry for the
version you need, or build from source.

This directory is the authoritative source in the OrbitSpace repository. Only
allowlisted SDK source, tests, examples, public contracts and build files are
exported to `orbitmesh-official/orbitspace-java-sdk`. Public source uses standard
`v0.x.y` tags; the private source release trigger uses `sdk-java/v0.x.y`.
Maven Central supplies the binary, source and Javadoc JARs.

## Documentation / 开发文档

Start with the Developer Center to register an application and obtain a scoped
API Token or OAuth credential. Use the Java handbook for installation, client
configuration, Task input/replies, resumable events and verified downloads.

从开发者中心了解应用接入与认证，按 Java 手册完成安装和任务交互；完整参数与响应模型可在 API 参考中查看。

| Resource / 内容 | English | 中文 |
| --- | --- | --- |
| Developer Center / 开发者中心 | [Open](https://developer.orbitspace.dev/en/) | [打开](https://developer.orbitspace.dev/zh-CN/) |
| Java SDK handbook / Java SDK 手册 | [Java integration guide](https://docs.orbitspace.dev/en/developers/java-sdk/) | [Java 接入指南](https://docs.orbitspace.dev/zh-CN/developers/java-sdk/) |
| API reference / API 参考 | [Public REST APIs](https://developer.orbitspace.dev/en/reference/tasks/) | [公开 REST API](https://developer.orbitspace.dev/zh-CN/reference/tasks/) |
| Authentication / 认证与授权 | [API Tokens & OAuth](https://docs.orbitspace.dev/en/integrations/authentication/) | [API Token 与 OAuth](https://docs.orbitspace.dev/zh-CN/integrations/authentication/) |
| Product documentation / 产品文档 | [Documentation](https://docs.orbitspace.dev/en/) | [文档首页](https://docs.orbitspace.dev/zh-CN/) |

For a runnable backend example, see [TaskExample.java](examples/TaskExample.java).
The [SDK center](https://developer.orbitspace.dev/en/sdk/) ([中文](https://developer.orbitspace.dev/zh-CN/sdk/)) provides installation details for all official languages.

## Install

Use JDK 17+ with Maven or Gradle and the standard Maven Central repository.

Maven:

```xml
<dependency>
  <groupId>dev.orbitspace</groupId>
  <artifactId>orbitspace-sdk</artifactId>
  <version>0.2.0</version>
</dependency>
```

Gradle:

```kotlin
repositories { mavenCentral() }
dependencies { implementation("dev.orbitspace:orbitspace-sdk:0.2.0") }
```

[Registry versions](https://central.sonatype.com/artifact/dev.orbitspace/orbitspace-sdk/versions)
are authoritative for public availability. API Tokens and OAuth client secrets
belong in your backend's secret store, not build files.

## Build from source

Use JDK 17+ and Maven 3.8.7+. Run `mvn verify` in this directory, then `mvn install`
to install into your local Maven repository. Consumers of the published
JAR do not require OpenAPI Generator, Buf, protobuf, gRPC or a Spring framework.
The checked-in client covers all 330 operations in the canonical public REST API.
Do not use the private control-plane protobuf client as an application SDK.

## API Token and Task lifecycle

```java
import dev.orbitspace.sdk.*;
import dev.orbitspace.sdk.model.*;
import java.time.Duration;

OrbitSpaceClient client = OrbitSpaceClient.builder()
    .tenantId(tenantId)
    .token(apiTokenFromSecretStore)
    .build();
Task task = client.tasks().create(new CreateTaskRequest()
    .workspaceId(workspaceId)
    .workspaceAgentBindingId(bindingId)
    .input("Summarize the supplied document.")
    .idempotencyKey(durableBusinessJobKey));
try (Cancellation cancellation = Cancellation.after(Duration.ofMinutes(10))) {
    var result = client.tasks().waitFor(task.getId(), cancellation);
    // Inspect result.state(): waiting_input, waiting_approval and paused are not success.
}
```

The [backend example](examples/TaskExample.java) reads a scoped API Token and
durable job key from environment variables without printing either. Client
secrets and model-provider Keys never belong in a browser bundle or mobile app.

`Tasks.inputRequests` / `getInput` load the latest input request. `replyInput`
requires its exact `expected_state_version` and a persistent reply idempotency
key. Read a fresh Task snapshot before `resume`, `pause`, `retry` or `cancel`.
Versions and event cursors stay decimal/opaque strings, including above 2^53.
Writes are never automatically replayed, even when they have an idempotency key.
For uncertain admission, reconcile using the same business key rather than
creating another job. Scope names do not replace project authorization.

## OAuth

```java
ClientCredentials provider = ClientCredentials.builder(tokenEndpoint, clientId)
    .secret(secretFromVault)
    .scope("tasks:read tasks:write artifacts:read")
    .build();
OrbitSpaceClient client = OrbitSpaceClient.builder()
    .tenantId(tenantId).tokenProvider(provider).build();
```

Configure the issuer's actual token endpoint; do not guess it from the API domain.
HTTPS is required, with HTTP allowed only on loopback. The provider supports
`client_secret_basic` (default), `client_secret_post`, and `private_key_jwt` with
an assertion signer receiving the validated token endpoint audience. Issuance is
single-flight per provider, cached with early renewal when expiry exists; a
cancelled waiter does not cancel another caller's issuance. Missing expiry is
not cached long-term. `invalidate()` clears cached access tokens. Construct a new
provider when credentials rotate. Providers are not implicitly shared across
tenants. Use `TokenProvider` to connect an existing PKCE/OIDC token manager;
this backend SDK does not implement interactive browser login.

## Streams and recovery

`tasks().watch`, `invocations().watch`, and `goals().watch` require a bounded
`Cancellation`. The handler receives raw event ID, event type and data. Return
false to stop locally. Closing a cancellation or interrupting a local operation
does not cancel the remote Task.

`SseStream.Options(after, committedCursor, maxReconnects, maxEventBytes)` accepts
a durable committed-cursor supplier. Reconnect reads this supplier and sends
`Last-Event-ID`; an observed cursor is not automatically promoted to a business
acknowledgement. Commit effects and cursor atomically in your own storage before
returning from the handler. Without a supplier, reconnect reuses the initial
cursor; applications must tolerate duplicate events. EOF discards incomplete
frames, never promoting their event ID. History-gap API errors remain visible
instead of silently switching to live-only events. Frames, retries and lifetime
are bounded; UTF-8, BOM, CR/LF and multiline data follow SSE parsing rules.

`observe` and `waitFor` use authoritative REST snapshots driven by SSE. They
never poll while idle and throttle snapshots to a minimum interval of 500ms.
They stop for intervention or terminal states; callers decide whether to answer
input, approve, resume or retry. Raw `watch` remains the entry point for durable
business-event consumption. Automatic approval is not an SDK feature.

## Errors, transport and downloads

`ApiError` exposes HTTP status, semantic code/reason and request ID (header first,
then the body). It supports text codes, numeric-code/text-reason Kratos errors
and nested error codes without putting a raw error
body into ordinary logs. Generated APIs share HTTP error normalization and return typed responses;
transport/decoding failures use their native `ApiException`. REST has a 30-second default deadline and bounded GET/HEAD
retries with jitter/Retry-After. API credentials are confined to the exact API
origin and slash-bounded `/api/v1` prefix. Redirects, cookies and implicit HTTP
authentication are disabled. A supplied transport is trusted application code
and must not inject credentials into unrelated requests.

`artifacts().downloadFile(id, path, options, cancellation)` obtains a scoped
receipt and downloads without API authentication/tenant headers. Supply a byte
limit. The API's `/api/v1/artifact-downloads/` path is allowed by default; S3/CDN
origins need explicit `Destination` entries with slash-bounded prefixes. Downloads
check expiry, exact size and SHA-256 before atomic replacement of the destination.
Private staging files are cleaned on failure; an existing file remains intact.
Default transport-error stack traces redact signed URLs; explicit diagnostic
access is opt-in through `DownloadTransportException.diagnostics()`.

## Full API and boundaries

```java
import dev.orbitspace.sdk.api.TaskServiceApi;
Task task = client.api(TaskServiceApi.class).taskServiceGetTask(taskId);
```

Generated models retain unknown string enums and decimal-string int64 fields.
Optional JSON values distinguish an unset field from an explicitly supplied null;
optional collections remain absent until supplied, including an explicit empty list.
`client.api(...)` uses the same credential boundary as resource helpers. The
embedded `META-INF/orbitspace/public-contract.json` records admitted operations;
Worker/Host enrollment, platform administration and secret leasing are excluded.

This is an application SDK, not a Runtime installation kit, A2A message binding,
Webhook verifier, Android SDK or durable Inbox. Authorization policy, shared
memory review, customer isolation and business transaction storage remain
application responsibilities. See the [Java handbook](https://docs.orbitspace.dev/en/developers/java-sdk/)
and [中文接入手册](https://docs.orbitspace.dev/zh-CN/developers/java-sdk/) for integration details.

## Reproducible generated source

The packaged public contract remains OpenAPI 3.1. A separate, generator-only
`api/java-input.yaml` projects this admitted subset to 3.0.3, keeps string enums
open and marks arbitrary JSON values nullable. The hash-pinned native Java
generator uses a checked template override so optional nullable fields start
undefined. It never silently lowers newer JSON Schema constructs: unsupported
projection changes fail qualification. `scripts/generate.sh --check` verifies
checked-in sources and lifecycle tests cover null/unset/empty-list semantics.
Consumers use the checked-in sources or JAR and do not run this generator.

Apache-2.0. See LICENSE.
