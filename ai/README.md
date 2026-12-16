# Bolna Java Voice AI

This Spring Boot service implements one caller turn at a time. Spring AI's
`ChatClient` handles replies and its transcription model handles uploaded audio.
A Java speech adapter sends voice instructions and adds a sample-accurate pause.

## Project structure

```text
src/main/java/com/bolna/ai/
  AiApplication.java
  config/       Spring Security configuration
  controller/   HTTP endpoints and response formatting
  dto/          Request validation and response payloads
  model/        Caller transcripts and delivery settings
  service/      Voice-turn orchestration, chat, transcription, and synthesis
  telephony/    Twilio call setup, Media Streams, and live OpenAI transcription
  repository/   Persistence package for when stored agents or conversations are added
frontend/       React and TypeScript sources, type checking, and bundle build
src/main/resources/
  templates/    Thymeleaf shell for the sign-in and call screens
  application.properties
src/test/java/com/bolna/ai/
  AiApplicationTests.java
  service/VoiceTurnTests.java
```

## Run locally

Use JDK 21 or later, Maven, Node.js with npm, and an OpenAI API key. Maven
installs the locked frontend dependencies, type-checks the TSX, and includes
the bundled React UI in the Spring Boot artifact. From `ai` in PowerShell:

```powershell
$env:OPENAI_API_KEY = '<your key>'
$env:SPRING_SECURITY_USER_PASSWORD = '<your local password>'
mvn spring-boot:run
```

The API binds to `127.0.0.1:8080` by default. HTTP Basic uses the username
`bolna`. The examples prompt for the password.

Use `mvn package` to build the executable JAR and
`java -jar target/ai-0.0.1-SNAPSHOT.jar` to start it with the same environment.

Stream text deltas as server-sent events:

```powershell
curl.exe -N -u bolna --json '@turn.json' http://127.0.0.1:8080/api/turns/reply
```

Render a text turn or uploaded recording to WAV:

```powershell
curl.exe --fail -u bolna --json '@turn.json' -o reply.wav http://127.0.0.1:8080/api/turns/voice
curl.exe --fail -u bolna -F 'audio=@caller.wav' -o reply.wav http://127.0.0.1:8080/api/turns/voice
```

Example `turn.json`:

```json
{"transcript":"I lost my job last month. I can't pay this week."}
```

Try `I'm driving, make it quick.` for brisk delivery. Distress uses a softer
voice instruction, slower speech, and 600 ms of generated silence. Urgency
uses faster speech and minimal pauses. The speech adapter sends delivery controls
as separate fields. Uploaded audio is limited to 10 MB.

Run tests with `mvn test`. The tests use a placeholder provider key and perform
no live provider requests.

## Browser sign-in

Browser users authenticate with OpenID Connect before opening the call page,
scanning a shared QR link to it, or using its browser voice endpoint. The
Thymeleaf shell loads the React TSX bundle. Spring Security handles the
authorization-code exchange, PKCE, state and nonce validation, and ID-token
validation.

For Google, register a Web OAuth client with the exact callback
`http://localhost:8080/login/oauth2/code/google` for local development, or
`https://voice.example.com/login/oauth2/code/google` on your TLS host:

```powershell
$env:SPRING_PROFILES_ACTIVE = 'google'
$env:BOLNA_GOOGLE_CLIENT_ID = '<Google web OAuth client ID>'
$env:BOLNA_GOOGLE_CLIENT_SECRET = '<Google web OAuth client secret>'
$env:OPENAI_API_KEY = '<your OpenAI API key>'
mvn spring-boot:run
```

For local development, put the credential values in `ai/.env` and set `SPRING_PROFILES_ACTIVE=google` in that file. Spring Boot imports it when you run `mvn spring-boot:run`. Credentials exported directly to the process also activate the Google profile automatically. Open `http://localhost:8080/call`. Other OpenID Connect providers can be added
with Spring Boot's standard client registration and provider configuration,
including the `openid` scope and their issuer URI.

The browser receives an opaque, HttpOnly, SameSite=Lax `BOLNA_SESSION` cookie.
The server associates that session with the provider's issuer and subject,
rotates its ID on sign-in, expires it after 24 hours of inactivity, and
invalidates it on sign-out. `GET /session` returns the signed-in user's identity
without credentials. Voice uploads and logout require a CSRF token. Provider
access and refresh tokens are discarded because this app uses the provider only
for sign-in.

The `mysql` profile stores browser sessions in MySQL. Reloading the page or
restarting the app keeps an active session when the browser retains its cookie.
The 24-hour inactivity timeout and sign-out still apply. Without MySQL or
Redis, sessions are held in application memory.

To use Redis as the session store, enable the `redis-sessions` profile and
configure `SPRING_DATA_REDIS_URL` for your shared, private Redis instance.
When both profiles are active Redis stores sessions. For HTTPS
deployment, also enable the `production` profile. That profile uses secure
cookies and forwarded headers. Configure the trusted proxy to overwrite
client-supplied forwarding headers. For example, use
`SPRING_PROFILES_ACTIVE=google,redis-sessions,production`.

The operator API remains separate and requires its configured Basic
credentials. Twilio callbacks use Twilio signatures. A native phone call
carries phone-network signaling, so it has no browser OAuth identity.

## MySQL user accounts

Create a MySQL database named `bolna` (or use a dedicated database of your
choice). Set `MYSQL_URL`, `MYSQL_USERNAME`, and `MYSQL_PASSWORD` in `ai/.env`,
then set `SPRING_PROFILES_ACTIVE=google,mysql` and run `mvn spring-boot:run`.
The database account needs permission to apply Flyway migrations when the app starts.

Flyway creates the `users` and Spring Session tables. A successful OpenID Connect sign-in inserts
or updates a row keyed by issuer and subject, with a display name and login
timestamps. The user table holds no provider tokens.

## Shareable call page

The URL `/call` and the image at `/call/qr.png` lead visitors to the same
page after sign-in. On a phone, **Open phone dialer** opens a `tel:` link to the configured
Twilio number. The visitor places the call in the native phone app. Browser
voice records one message at a time and plays back the agent's reply.

```powershell
$env:BOLNA_CALL_PAGE_ORIGIN = 'https://voice.example.com'
$env:BOLNA_CALL_PAGE_PHONE_NUMBER = '+12025550107'
$env:BOLNA_BROWSER_VOICE_ENABLED = 'true'
```

Use a phone number configured for the inbound Twilio webhook below. The page
uses `TWILIO_PUBLIC_ORIGIN` when `BOLNA_CALL_PAGE_ORIGIN` is unset. For local
testing it defaults to `http://localhost:8080/call`. For QR sharing, set a
public HTTPS origin that the scanning device can reach. Browser microphone
access requires HTTPS or localhost and the visitor's permission.

Expose `/call`, `/call/config`, `/call/qr.png`, and `/call/assets/*` on the
public host. Expose `POST /call/voice` there when enabling browser voice.
Browser voice is disabled by default because it makes billable model calls.
When enabled, each app instance allows three concurrent turns and 20 turns
per minute by default. Configure these with
`BOLNA_BROWSER_VOICE_MAX_CONCURRENT_TURNS` and
`BOLNA_BROWSER_VOICE_TURNS_PER_MINUTE`.

## Twilio calls

Enable inbound calls with these environment variables in addition to the OpenAI key:

```powershell
$env:BOLNA_TWILIO_ENABLED = 'true'
$env:TWILIO_PUBLIC_ORIGIN = 'https://voice.example.com'
$env:TWILIO_AUTH_TOKEN = '<Twilio account auth token>'
mvn spring-boot:run
```

Expose the service through TLS on public port 443. Preserve request paths,
the `X-Twilio-Signature` header, and WebSocket upgrades at the proxy. The app
binds to loopback by default. Set `SERVER_ADDRESS` if it needs to listen on
another interface behind the proxy. Route the three callback paths publicly and
keep the Basic-authenticated application API on your operator network.

| Endpoint | Configuration |
| --- | --- |
| `POST /api/twilio/voice` | Set this as the Twilio number's incoming Voice webhook. It returns bidirectional `<Connect><Stream>` TwiML. |
| `WSS /api/twilio/media` | Twilio opens this stream from the returned TwiML. |
| `POST /api/twilio/status` | Media Streams and outbound call progress use this URL. Set it as the number's inbound call status callback to receive inbound completion events. |
| `POST /api/twilio/calls` | Optional authenticated operator endpoint for outbound calls. |

OpenAI Realtime transcribes Twilio's incoming audio. Spring AI streams
the model's reply, and speech synthesis sends completed segments to Twilio
as headerless 8 kHz G.711 mu-law. Speech start cancels the current reply and
clears Twilio's playback queue. History keeps assistant segments acknowledged
before the clear. A partly played segment may be omitted because Twilio
acknowledges complete segments. History and call limits are process-local.

To enable outbound dialing, also set `BOLNA_TWILIO_OUTBOUND_ENABLED=true`,
`TWILIO_ACCOUNT_SID`, `TWILIO_FROM_NUMBER` (your Twilio number or verified
E.164 caller ID), and `SPRING_SECURITY_USER_PASSWORD`. Send the JSON
`{"to":"+12025550101"}` to `/api/twilio/calls` with Basic auth from the
operator network. The response includes Twilio's Call SID. If the HTTP result
is ambiguous, look up the call in Twilio before resubmitting.

The default limit is 20 simultaneous media connections per process
(`TWILIO_MAX_CONCURRENT_CALLS`) and 30 minutes per connection.
`TWILIO_GREETING` sets the opening message. Test inbound and outbound calls
against your Twilio number, including a caller interrupting the agent during a
reply, before routing customer traffic.

## Migration status

The one-turn WAV and SSE endpoints are available independently of Twilio.
The call path still needs a live-provider test and latency and audio-quality
measurements. Durable conversation and callback storage, outbound idempotency
across restarts, deployment monitoring, and agent workflow management remain
open.

## Callback requests, recordings, and voicemail

Enable the MySQL profile and set these variables in the local `.env`:

```properties
BOLNA_TWILIO_ENABLED=true
BOLNA_CALLBACKS_ENABLED=true
BOLNA_TWILIO_TRANSCRIPT_ENABLED=true
BOLNA_TWILIO_RECORD_AGENT_CALLS=true
TWILIO_VERIFY_SERVICE_SID=VA...
TWILIO_MESSAGING_SERVICE_SID=MG...
```

Set the Twilio account, auth token, outbound caller ID, and public HTTPS origin
as described above. The signed-in caller requests a callback from `/call`,
confirms the SMS code, and submits the request. The first attempt is due
immediately. Each missed call schedules the next attempt 24 hours after the
previous attempt was initiated. A completed call with a human ends the sequence.
An answering machine receives a voicemail when Twilio detects the end of its
greeting. After the third miss, the app queues one SMS. Provider failures with
an uncertain outcome go to `needs_review` so the scheduler avoids duplicate calls.

Point a dedicated inbound voicemail number's Voice webhook at
`POST /api/twilio/follow-up/voicemail`. Operators can list inbound messages at
`GET /api/voicemails` and play one at `GET /api/recordings/{recordingSid}`.
Inbound calls to the agent can be recorded after a spoken disclosure. Direct
inbound calls and voicemail are indexed by Twilio Call SID without an
authenticated app user. Operators can read the corresponding agent-call
transcript at `GET /api/call-transcripts/{callSid}`. Callback recordings and
transcripts are scoped to the signed-in user. Twilio stores the audio and
MySQL stores recording references and live call transcripts.

## Inbound call bursts

Configure a shared Redis instance with `SPRING_DATA_REDIS_URL`. Set
`BOLNA_TWILIO_QUEUE_ENABLED=true` on every web and media instance. This uses
Redis independently of the browser session store.

Set `BOLNA_TWILIO_QUEUE_CAPACITY` to the tested aggregate number of live agent
calls, with the same value on every instance. The default is 20 across the
deployment. `TWILIO_MAX_CONCURRENT_CALLS` controls the separate per-instance
limit. Set `BOLNA_TWILIO_QUEUE_MAX_WAIT_SECONDS` to the wait limit (default
120 seconds). Configure the load balancer to forward the signed POST routes
under `/api/twilio/admission/` and upgrade `/api/twilio/media` WebSockets.

Twilio holds callers while the queue head waits for an agent slot. Redis
expires slots after a worker stops renewing them. Callers can press 1 to leave
a voicemail when the voicemail inbox is configured. At the wait limit or if
the Twilio queue is full, the app offers voicemail and directs callers to
the website to request a callback. Without an inbox, it asks callers to try
again and ends the call.

Scheduled callbacks pause when the live queue is polling for a slot or agent
capacity is full. `BOLNA_TWILIO_OUTBOUND_INTERVAL_MS` controls the minimum
interval between scheduled outbound voice submissions (default 1000 ms).

## AWS voice workload

Twilio continues to manage phone calls, the live hold queue, voice media,
voicemail, and SMS. Use a shared ElastiCache Valkey or Redis OSS primary
endpoint for admission. The optional [voice slots stack](infra/aws/voice-slots.yml)
creates a private, TLS-enabled Valkey replication group in existing VPC
subnets. Use its `RedisUrl` output as `SPRING_DATA_REDIS_URL`.

The [voice jobs stack](infra/aws/voice-jobs.yml) creates two SQS queues,
their dead-letter queues, an SNS recording event topic, and a task IAM
policy. Deploy that stack with `CAPABILITY_IAM` and attach
`VoiceJobTaskPolicyArn` to the ECS **task role** or the role used by the app.
The AWS SDK uses its default credentials provider chain. Configure the app
with the stack outputs and keep the signed Twilio callbacks pointed to the
app's public HTTPS host. On larger deployments, set
`BOLNA_AWS_WORKER_ENABLED=false` on the web and media tasks and `true` on
dedicated worker tasks. Keep `BOLNA_AWS_JOBS_ENABLED=true` on both so web tasks
write to the outbox and only the worker tasks poll AWS. Attach the AWS job
policy to the worker task role.

```properties
SPRING_PROFILES_ACTIVE=google,mysql,production
SPRING_DATA_REDIS_URL=rediss://<primary-endpoint>:6379
BOLNA_TWILIO_ENABLED=true
BOLNA_TWILIO_QUEUE_ENABLED=true
BOLNA_CALLBACKS_ENABLED=true
BOLNA_AWS_JOBS_ENABLED=true
AWS_REGION=<stack-region>
BOLNA_AWS_CALLBACK_QUEUE_URL=<CallbackQueueUrl>
BOLNA_AWS_RECORDING_QUEUE_URL=<RecordingQueueUrl>
BOLNA_AWS_RECORDING_TOPIC_ARN=<RecordingTopicArn>
```

Retain the Twilio, MySQL, and OpenAI settings documented above. Place the
tasks in a network that can reach the private cache and database and has
outbound access to SQS, SNS, Google, OpenAI, and Twilio as required by each
task's role. Enable the existing transcript and recording
flags to capture both parts of call history.

MySQL keeps callback due times and attempt numbers. The relay publishes due
work to SQS, and workers claim the matching attempt in MySQL before calling
Twilio. Redis limits shared outbound starts and gives callers in the hold
queue priority. If Redis defers a call or a publish is lost, its MySQL row
remains due for later publication. Uncertain Twilio outcomes go to
`needs_review` to avoid automatically dialing or texting twice.

The signed Twilio recording webhook writes a MySQL outbox row before
acknowledging it. The relay publishes `recording.ready` through SNS to the
recording SQS queue, and its worker indexes the recording before
acknowledging delivery. Messages contain job or recording identifiers and
metadata. Audio remains on Twilio. Consumers expect duplicate deliveries,
and permanently invalid queue messages go to the configured dead-letter queue.

For analytics, subscribe another consumer to the recording event topic and
forward its events to Kinesis Data Streams or an existing Kafka/MSK pipeline.
The live audio WebSocket and admission decisions stay outside that event
pipeline.
