# forwarder
An HTTP Request Forwarder built with Spring Boot WebFlux

Every request is sent to one target, and the target's status, headers and body are streamed back
unmodified.

## Running

### Docker

```bash
docker run -d --name forwarder -p 8080:8080 \
  -e FORWARDER_TARGET_HOST=https://example.com \
  banyazavi/forwarder
```

```bash
curl localhost:8080/health    # {"groups":["liveness","readiness"],"status":"UP"}
docker logs -f forwarder      # Follow the logs
docker rm -f forwarder        # Stop and remove
```

To reach a server running on the Docker host itself, add
`--add-host host.docker.internal:host-gateway` and use `http://host.docker.internal:<port>` as the
target.

The image has a health check, so `docker ps` shows whether the server is `healthy`.

### Docker Compose

The same target in a `compose.yaml`, with a shorter timeout and access logging turned on:

```yaml
services:
  forwarder:
    image: banyazavi/forwarder
    ports:
      - "8080:8080"
    environment:
      FORWARDER_TARGET_HOST: https://example.com
      FORWARDER_RESPONSE_TIMEOUT: 30s
      ACCESS_LOGGING_ENABLED: "true"
    restart: unless-stopped
```

```bash
docker compose up -d
curl localhost:8080/health
docker compose down
```

To forward to another service in the same file, use its service name as the host. The name must not
contain underscores.

### Building the image

```bash
docker build -t banyazavi/forwarder .
```

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FORWARDER_TARGET_HOST` | (required) | `http(s)://host[:port][/path]`. Host names with underscores are not supported. |
| `FORWARDER_RESPONSE_TIMEOUT` | `60s` | Longest time without progress, both while sending the request and while waiting for or receiving the response. `0s` disables it. Connecting takes at most 5 seconds, or this value if it is shorter. |
| `ACCESS_LOGGING_ENABLED` | `false` | Log every request. |
| `SERVER_PORT` | `8080` | Port to listen on. |

## What changes on the way

- `Host` becomes the target's. The original is sent as `X-Forwarded-Host` and `X-Forwarded-Proto`,
  unless the request already has them.
- The client's address is appended to `X-Forwarded-For`.
- `X-Original-IP` is added: the first `X-Forwarded-For` address received, or else the client's address.
  Clients can set `X-Forwarded-For` themselves, so do not rely on it for access control.
- Hop-by-hop headers such as `Connection` are dropped.
- URLs and headers are limited to 64 KiB, in both directions.
- `GET /health` is answered by the forwarder itself.
- WebSocket and other protocol upgrades are not supported.

## Errors

When forwarding fails, the forwarder answers with a JSON body that contains `"source": "forwarder"`,
which tells its errors apart from the same status sent by the target:

| Status | Meaning |
|---|---|
| `502` | Could not connect to the target, or it closed the connection without a response |
| `504` | Connecting to the target or waiting for its response took too long, or the request body stalled |

If the target fails after the response has started, the connection is closed.

Requests that cannot be forwarded at all are rejected without a body: `400` when malformed, `414`
when the URL is too long and `431` when the headers are too large.

Idle client connections are closed after 75 seconds.

## Development

Requires JDK 25.

```bash
./gradlew build
```

## License

[MIT](LICENSE)
