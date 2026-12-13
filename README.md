# CarvixBridge

Paper 1.21.11 HTTPS metrics bridge. Build target: Java 21 (also runs on newer compatible Java versions).

## Build locally

1. Install JDK 21 and Maven.
2. Open this project folder in a terminal.
3. Run `mvn clean package`.
4. The plugin will be at `target/CarvixBridge.jar`.
5. Put the JAR into the server's `plugins` folder and restart Paper.
6. Edit `plugins/CarvixBridge/config.yml`, set `api-url` and a long private `bridge-token`, then restart.

## GitHub build

Upload this folder to a GitHub repository. The included workflow builds the JAR on every push. Open **Actions**, select the latest successful **Build CarvixBridge** run, then download the `CarvixBridge` artifact.

## Task response format

The endpoint may return:
```json
{"status":"ok","tasks":[
  {"id":123,"task_type":"command","target_path":"","payload":"say Hello from Carvix"},
  {"id":124,"task_type":"config","target_path":"ClearLag/config.yml","payload":"# managed text\nenabled: true\n"}
]}
```

Accepted commands are intentionally restricted to `say`, `list`, and `tps`. Commands are dispatched on the main server thread. Config payloads are saved only under `plugins/CarvixBridge/managed/`; they do not overwrite other plugins' live configuration. `plugin_source` is rejected. Tasks are deduplicated in memory for the current plugin session.

## Security notes

- Use HTTPS and a long random token. Do not commit your real token to GitHub.
- The website endpoint must authenticate the token and validate task data too.
- Do not expose this endpoint publicly without rate limiting and authentication.
- Remote plugin installation/source execution is intentionally not implemented.
