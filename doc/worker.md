# A worker: running srun's jobs inside your own network

[srun](https://srun.dev) is the job scheduler of the Strims Backend Suite: it says when a
job runs and keeps each run's log and result. It runs on the open internet, so it cannot
call a database or a service that only answers inside your network. A **worker** closes
that gap from your side: a process you start where your systems are, which asks srun for
the runs that are due, runs them there and reports.

```
   srun (internet)                    your network
  ┌───────────────┐   HTTPS, outbound  ┌──────────────────────────────────────────┐
  │ jobs, runs,   │ ◀───────────────── │ bbrun worker ──▶ your databases and APIs │
  │ logs, results │                    │    bbrun.yaml                            │
  └───────────────┘                    └──────────────────────────────────────────┘
```

- Every call goes **out**, to srun, over HTTPS. Nothing listens: no port to open, no VPN.
- The addresses and credentials of your systems stay in `bbrun.yaml` on the worker's
  machine. srun never sees them; a job's script names a resource (`ledger`) and nothing more.
- A job of kind `bbrun` brings a script, which the worker runs with the run's payload as
  its `request`. Its `print` lines are the run's log, the value it returns the run's outputs.

There are two ways to run one: the `bbrun` command, or a few lines in a Java service of
yours.

## With the command

1. **Make the worker's key.** In keybe, in the project and environment whose jobs the
   worker runs: an API client for the workers alone, and a key of it with the grant
   `JOBS_WORK` and nothing else. Limit it to the pool (and zone) it works and to your
   network's outgoing addresses, so it is of no use elsewhere.

2. **Write `bbrun.yaml`** in the worker's folder: the resources its scripts may call.

   ```yaml
   defaultEnvironment: production
   environments:
     production:
       resources:
         ledger:
           baseUrl: "http://ledger.internal:9000"
           auth: { type: bearer, token: "${LEDGER_TOKEN}" }
         stock:
           type: sql
           engine: postgresql
           host: db.internal
           database: stock
           username: reader
           password: "${STOCK_PASSWORD}"
   ```

3. **Start it**, with srun's API address for the environment (srun's dashboard shows it
   under API) and the pool its jobs name:

   ```bash
   bbrun worker https://srun.dev/acme/prd/api --pool dc1 --key-file /etc/bbrun/worker.key
   ```

   ```text
   2026-12-02T16:35:26Z [dc1-worker-1] bbrun 1.3.0: runs of pool dc1 at https://srun.dev/acme/prd/api, 2 at a time
   2026-12-02T16:35:26Z [dc1-worker-1] resources of /etc/bbrun/bbrun.yaml (production): ledger, stock
   2026-12-02T16:35:26Z [dc1-worker-1] scripts read no files and no environment variables
   ```

   It then shows in srun's dashboard (Workers) and takes the runs of that pool. Add
   `--check` to read everything, print these lines and stop without calling srun.

4. **Give a job that pool** in srun: kind `bbrun`, pool `dc1`, and its script.

   ```bbrun
   ledger.get("/accounts/" + request.account)
   assert response.status == 200
   return { "account": request.account, "balance": response.body.balance }
   ```

| Option | Default | |
| --- | --- | --- |
| `<address>` | | srun's API address: `https://srun.dev/<project>/<environment>/api`. `https` only (`http` for `localhost`, for tests). |
| `--pool <pool>` | | The pool whose runs it takes. Required. |
| `--zone <zone>` | none | The project zone it runs in: it also takes the runs of jobs that name that zone. |
| `--name <name>` | the host name | This instance's name, as srun shows it. |
| `--slots <n>` | 2 | How many runs at a time, 1 to 64. |
| `--key-file <file>` | `BBRUN_WORKER_KEY` | The file that holds the key, readable by its owner only (`chmod 600`). Without it the key is the environment variable `BBRUN_WORKER_KEY`. Never an argument: a process list shows arguments. |
| `-c <file>`, `-e <environment>` | `bbrun.yaml` here, its default environment | The configuration and the environment whose resources scripts reach. |
| `--allow-files <folder>` | no files | Scripts read files in this folder and below. |
| `--allow-env <NAME>,…` | none | Environment variables scripts read with `env()`. |
| `--check` | | Say what it would run with, and stop. |

**As a service**: any supervisor that restarts a process will do. A systemd unit:

```ini
[Service]
User=bbrun-worker
WorkingDirectory=/etc/bbrun
ExecStart=/usr/local/bin/bbrun worker https://srun.dev/acme/prd/api --pool dc1 --key-file /etc/bbrun/worker.key
Restart=always
NoNewPrivileges=true
```

On `SIGTERM` the worker takes no more runs, gives the running ones 30 seconds to finish,
then interrupts them: those runs end `failed`, and srun retries them when the job says so.

## From Java

The same worker is a class of `bbrun-core`, for a service that already holds the
connections and the code:

```java
IntegrationEngine engine = IntegrationEngine.fromConfig(Path.of("bbrun.yaml"))
        .environment("production")
        .noFiles().env(Map.of())               // what scripts may see of this machine: nothing
        .service("orders", orders)             // your own Java, callable from scripts
        .build();

Worker worker = Worker.at("https://srun.dev/acme/prd/api")
        .key(key)
        .pool("dc1")
        .slots(4)
        .scripts(engine)                       // runs the scripts of bbrun jobs
        .task((payload, context, log) -> {     // does the work of task jobs, in Java
            log.line("INFO", "Exporting " + payload.get("merchant"));
            return exports.run((String) payload.get("merchant"));
        })
        .build();

Runtime.getRuntime().addShutdownHook(new Thread(worker::stop));
worker.run();                                  // until stop()
```

| Call | |
| --- | --- |
| `Worker.at(address)` | srun's API address. |
| `key`, `pool` | Required. `zone`, `name`, `slots`, `version` as the command's options. |
| `scripts(IntegrationEngine)` | Runs jobs of kind `bbrun`. The engine decides what scripts reach: its resources, the host's services, and of the machine what `files`/`noFiles` and `env` leave ([Scripts the host did not write](embedding.md#scripts-the-host-did-not-write)). |
| `task(Task)` | Runs jobs of kind `task`: `(payload, context, log) -> outputs`. An exception fails the run with its message. The thread is interrupted when the run is cancelled, times out or the worker stops. |
| `log(Consumer<String>)` | Where the worker's own lines go (default: standard output). |
| `run()`, `stop()` | `run` waits until `stop`; `stop` drains for 30 seconds. |

A worker needs `scripts` or `task`, and may have both. A job of the kind it lacks fails
with a message that says so.

`context` is what the worker knows of the run, the same for a script and a task: `runId`,
`job`, `jobName`, `projectId`, `environment`, `zone`, `pool`, `worker`, `scheduledAt`,
`attempt`, `trigger`.

## Answering Kombi's API calls

[Kombi](https://kombi.dev) publishes an HTTP API whose operations are bbrun scripts. An
operation (or a consumer of a queue) that names a `pool` has its script run by a worker of
that pool instead of by Kombi: the same worker, with nothing more to set up. Your apps call
Kombi on the internet; the script runs here, against the resources of `bbrun.yaml`.

```bbrun
ledger.get("/accounts/" + request.params.account)
assert response.status == 200 : "No such account"
header("Cache-Control", "no-store")
return response.body
```

The script sees the call as it does on Kombi: `request` (`method`, `path`, `params`,
`query`, `headers`, `body`) and `context` (`api`, `operation`, `caller`, `zone`, `host`, and
from the worker `pool`, `worker`, `runId`). `status(n)`, `header(name, value)` and the value
it returns are the answer; a failed `assert` answers 400 with its message, another error 500.
The caller waits, so a call is taken at once by a worker that is asking for work, is never
run twice, and answers 503 when no worker of the pool is there. The answer is at most 1 MiB.

## What a script can do on the worker's machine

Scripts are written in srun, by the members who may change the project's jobs. On a
worker a script reaches:

- the resources of the chosen environment of `bbrun.yaml`, with their credentials;
- the files under `--allow-files`, and the variables of `--allow-env`: by default none.

It cannot read another file (`bbrun.yaml` and the key file included: the worker refuses a
folder that holds them), read another environment variable, run a program, or call an
address that is not a resource. So what a job's author can do inside your network is what
the resources of `bbrun.yaml` allow: list only what jobs need, with accounts that can do
only what jobs need.

## What leaves the network

Everything the worker sends goes to srun's address, with the key in the `X-API-Key` header:

| Sent | When | Holds |
| --- | --- | --- |
| `POST /runs/next` | all the time | The worker's name, pool, zone and version. |
| `POST /runs/{id}/logs` | while a run runs | The run's log: what the script prints, its goals and steps, each call to a resource (name, operation, path, status, time; not bodies, not headers), and when it fails, bbrun's account of the failure. One such call stays open to hear a cancel at once. |
| `POST /runs/{id}/done` | at the end | `succeeded` or `failed`, a one-line summary, the value returned (64 KiB at most; 1 MiB for a call of Kombi's), the error, and the status and headers the script set. |

The script decides what leaves: what it prints or returns is kept by srun and shown to
the project's members. Paths are logged, so keep secrets out of paths and query strings.
The worker itself never sends `bbrun.yaml`, the key file, addresses, credentials, files
or environment variables.

## How a run goes wrong

| What happens | The run |
| --- | --- |
| A false `assert`, an error, an unknown resource | `failed`, with the error |
| The script runs past the job's `timeoutSeconds` | interrupted; `failed` |
| A member cancels the run in srun | interrupted within about a second; stays `cancelled` |
| The worker dies | srun marks it `timed_out` after a minute and retries it when the job has retries: a script should be safe to run twice |
| srun cannot be reached | log lines wait on the worker (the latest 5,000) and go with the next call that succeeds |
