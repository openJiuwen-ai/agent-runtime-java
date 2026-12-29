# manager-web

The Manager UI plus a small Spring Boot server that serves it. Default port: 5273.

- `frontend/` is the React + Vite UI. It is copied unchanged from
  `applications/manager/manager_web` in
  [openJiuwen/agent-runtime](https://gitcode.com/openJiuwen/agent-runtime) (branch `develop`;
  code repository, unverified against a tagged release). Do not edit it here. Make UI changes
  upstream and copy them again.
- `src/main/java/com/openjiuwen/manager/web` is the Java port of
  `manager_server/src/manager_server/manager_web.py`. It serves the built UI and relays API
  calls to Manager Server.
- `src/main/java/com/openjiuwen/manager/web/infrastructure` holds a copy of
  `manager_server/infrastructure/http_relay.py`, so this module does not depend on
  manager-server.

## What the server does

The routes are checked in the same order as the Python FastAPI routes:

| Request | Behaviour |
|---|---|
| `/api/{tail}` (any method) | Relayed to `<proxy-target>/api/{tail}`. The relay follows upstream redirects, so Manager's internal 307 for slash-terminated collections never reaches the browser. `/api/v1/user-console[/...]` returns 404. |
| `/idp/{tail}` (any method) | Relayed to `<proxy-target>/idp/{tail}` with the raw, still-encoded path. Redirects are passed through. On a 2xx answer the server starts the team-reclaim cascade in the background, before it returns the response (see below). |
| POST/PUT/PATCH/DELETE/OPTIONS on `/{prefix}/{tail}` | 404 |
| GET on any other path | A file from the dist directory if one exists. Otherwise `index.html` is returned (SPA history fallback). `/chat`, `/gateway-api`, `/file-api`, `/share-api`, `/ws` and `/manager-api` return 404 because they belong to User Web. |
| Any other method (for example HEAD `/`) | 405 `{"detail":"Method Not Allowed"}` with an `Allow` header, as FastAPI answers |

Relay rules:

- The relay forwards the method, the raw query string, the body and all headers. It drops
  hop-by-hop headers, `host`, `content-length` and `x-jiuwen-web-surface`.
- The timeout is 30 s. An unreachable upstream gives `502 "<tag> relay failed"`, where the tag
  is `api` or `manager`.
- Upstream status codes are passed through unchanged.
- gzip and deflate bodies are decoded, like httpx `response.content`.

Reclaim cascade, triggered only when Identity accepts the change:

| Identity call | Manager call |
|---|---|
| `DELETE /idp/v1/orgs/{g}` | `POST /api/v1/orgs/{g}/reclaim-teams` |
| `DELETE /idp/v1/orgs/{g}/members/{u}` | `POST /api/v1/users/{u}/reclaim-teams` |
| `DELETE /idp/v1/users/{u}` | `POST /api/v1/users/{u}/reclaim-teams` |
| `PUT /idp/v1/users/{u}/orgs` | `POST /api/v1/users/{u}/reclaim-teams` |

Each Manager call forwards the caller's `Authorization` header and has a 60 s timeout. The
calls run on a bounded background pool (`manager-web-reclaim-N`). Failures and rejections are
logged, never returned to the browser.

`index.html` is served with `__WORKSPACE_QUOTA_ENABLED_VALUE__` replaced by `true` or `false`,
taken from `WORKSPACE_QUOTA_ENABLED`. The rules for `Cache-Control`:

- Every HTML response gets `no-cache, must-revalidate`.
- Files under `/assets/` get `public, max-age=31536000, immutable` unless a value is already set.

## Building the UI

### Option A: package the UI into the jar (Maven profile `frontend`)

```bash
cd applications/manager/manager-web
mvn -Pfrontend package
```

The profile uses `com.github.eirslett:frontend-maven-plugin`. It does four things:

1. Installs Node `v20.18.1` and npm `10.8.2` under `target/node`. The global Node is not used.
   This step needs network access the first time.
2. Runs `npm ci` in `frontend/`.
3. Runs `npm run build` in `frontend/`, which runs `tsc && vite build`.
4. Copies `frontend/dist` into `target/classes/static`.

You can change the versions with `-Dfrontend.node.version=...` and
`-Dfrontend.npm.version=...`. The resulting jar, `target/manager-web-<version>-exec.jar`,
serves the UI from the class path, so no external directory is needed.

### Option B: build the UI separately (no profile)

```bash
cd applications/manager/manager-web/frontend
npm ci
npm run build          # writes frontend/dist
cd ..
mvn package            # jar without the UI
```

Without the profile the server serves an external dist directory (see `--dist` below).

Two notes about the copied Vite sources, which were written for the Python repository layout:

- `vite.config.ts` reads `VITE_*` variables from the parent folder of `frontend/`. Here that
  is this module's folder.
- `src/docs/eeSources.ts` loads the enterprise docs from `../../../../../docs/jiuwenswarm-ee`.
  From `frontend/src/docs` that path resolves to `applications/docs/jiuwenswarm-ee`. Copy the
  upstream `docs/jiuwenswarm-ee` folder there if the in-app docs pages should have content.
  The build succeeds without it, but those pages are then empty.

## Running

```bash
# Jar built with -Pfrontend (UI on the class path)
java -jar target/manager-web-<version>-exec.jar --proxy-target http://127.0.0.1:8765

# Jar built without the profile: point it at a dist directory
java -jar target/manager-web-<version>-exec.jar --dist frontend/dist

# From the IDE or the module directory: the default dist is ../manager-web/frontend/dist
mvn spring-boot:run
```

The server also accepts the command-line options of the Python `manager-web` script:

| Option | Environment variable | Default |
|---|---|---|
| `--host` | `MANAGER_WEB_HOST` | `localhost` |
| `--port` | `MANAGER_WEB_PORT` | `5273` |
| `--proxy-target` | `MANAGER_WEB_PROXY_TARGET` | `http://127.0.0.1:8765` (Manager Server REST; `/idp` also goes through it) |
| `--log-level` | `MANAGER_WEB_LOG_LEVEL` | `info` (`critical`, `error`, `warning`, `info`, `debug`, `trace`) |
| `--dist` | `MANAGER_WEB_DIST` (Java only, property `manager-web.dist`) | see below |
| - | `WORKSPACE_QUOTA_ENABLED` | `false` (pydantic booleans: `1/0`, `true/false`, `yes/no`, `on/off`, `t/f`, `y/n`) |

Option values can be written as `--opt value` or `--opt=value`. The legacy options
`--gateway-http-target`, `--gateway-ws-target`, `--user-web-target` and `--idp-target` are
accepted and ignored. `--idp-target` logs a warning: configure `MANAGER_WEB_IDP_TARGET` on
Manager Server instead. Other arguments go to Spring Boot unchanged, for example
`--server.shutdown=graceful`. If you set `server.port`, `server.address` or
`logging.level.root` explicitly, it overrides the values above.

Precedence, highest first: command-line option, environment variable (or a Java system
property), the `.env` file, the default. An empty variable such as `MANAGER_WEB_PORT=` counts as
unset, like pydantic's `env_ignore_empty`.

The server reads `.env` files from two places: `./.env`, and `../.env`. When you start it from
`applications/manager/manager-web`, `../.env` is the shared `applications/manager/.env` of the
Python services.

The server looks for the UI in this order:

1. The `--dist` option or the `manager-web.dist` property. The server does not start if this
   directory is missing.
2. The UI packaged in the jar (`classpath:static/index.html`, from `-Pfrontend`).
3. `../manager-web/frontend/dist`, resolved against the working directory. The server does not
   start if this directory is missing either.

A missing directory stops the server with `dist directory not found: <path>`, as in Python.

## Tests

```bash
mvn test
```

The tests port the Python test file `tests/unit_tests/test_manager_web_routing.py`. They also
cover:

- path matching for the cascade
- `index.html` injection and caching headers
- static files and protection against path traversal
- relay headers and gzip decoding
- the 502 answer
- settings and command-line parsing
- a context smoke test

## Differences from the Python server

- `Cache-Control` and the 405 answers are applied by the route handler. Responses that Tomcat
  produces itself, such as a 400 for a malformed URL, are not covered.
- `/actuator/health` is served by Spring Boot Actuator. It is the only path that does not fall
  back to `index.html`.
- Static files have no Range or conditional (304) handling. The ETag is derived from the
  modification time and the size, but its format differs from Starlette's.
- Brotli and zstd bodies are passed through compressed, with `Content-Encoding` kept, instead of
  being decoded.
- `Expect` request headers are not forwarded, because `java.net.http` refuses them.
- Redirects followed by the `/api` relay are limited by the JDK default of 5 hops. httpx
  allows 20.
