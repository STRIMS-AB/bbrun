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
- A job of kind `task` brings no script, only a payload that names the task. A worker knows
  two: `query`, one read of a database or an HTTP service answered with numbers only
  ([Queries](#queries)), and `describe`, which says what the worker is
  ([What a worker says of itself](#what-a-worker-says-of-itself)).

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
   bbrun worker https://00042.srun.dev/acme/prd/api --pool dc1 --key-file /etc/bbrun/worker.key
   ```

   ```text
   2026-12-02T16:35:26Z [dc1-worker-1] bbrun 1.6.0: runs of pool dc1 at https://00042.srun.dev/acme/prd/api, 2 at a time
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
| `<address>` | | srun's API address: `https://00042.srun.dev/<project>/<environment>/api` (put your organization's number in place of `00042`, as srun's dashboard shows it; the bare host is Strims' own organization). `https` only (`http` for `localhost` and `127.0.0.1`, for tests). |
| `--pool <pool>` | | The pool whose runs it takes. Required. |
| `--zone <zone>` | none | The project zone it runs in: it also takes the runs of jobs that name that zone. |
| `--name <name>` | the host name | This instance's name, as srun shows it. |
| `--slots <n>` | 2 | How many runs at a time, 1 to 64. |
| `--key-file <file>` | `BBRUN_WORKER_KEY` | The file that holds the key, readable by its owner only (`chmod 600`). Without it the key is the environment variable `BBRUN_WORKER_KEY`. Never an argument: a process list shows arguments. |
| `-c <file>`, `-e <environment>` | `bbrun.yaml` here, its default environment | The configuration and the environment whose resources scripts reach, and whose queries the worker keeps. |
| `--kfig <address>` | nothing from kfig | kfig's API address for the same environment: `https://00042.kfig.dev/<project>/<environment>/api` (put your organization's number in place of `00042`), `https` only (`http` for `localhost` and `127.0.0.1`, for tests). A call that names resources by their keys in kfig gets them from there ([Resources declared in kfig](#resources-declared-in-kfig)), and a query that names a key of kfig is answered ([Queries](#queries)). |
| `--no-scripts` | it runs scripts | The worker runs no script: it answers tasks only, which are queries ([A worker that runs no script](#a-worker-that-runs-no-script)). |
| `--allow-files <folder>` | no files | Scripts read files in this folder and below. |
| `--allow-env <NAME>,…` | none | Environment variables scripts read with `env()`. |
| `--check` | | Say what it would run with, and stop. |

**As a service**: any supervisor that restarts a process will do. A systemd unit:

```ini
[Service]
User=bbrun-worker
WorkingDirectory=/etc/bbrun
ExecStart=/usr/local/bin/bbrun worker https://00042.srun.dev/acme/prd/api --pool dc1 --key-file /etc/bbrun/worker.key
Restart=always
NoNewPrivileges=true
```

On `SIGTERM` the worker takes no more runs and tells srun so (`DELETE /workers/<name>`: srun
answers what it still asked for with nothing and hands it no call), gives the running ones 30 seconds to finish,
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

Worker worker = Worker.at("https://00042.srun.dev/acme/prd/api")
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
| `task(Task)` | Runs jobs of kind `task`: `(payload, context, log) -> outputs`. It gets every run that brings no script, with its payload as it is. An exception fails the run with its message. The thread is interrupted when the run is cancelled, times out or the worker stops. |
| `kfig(address)` | kfig's API address, as `--kfig`: the resources a call names are read there ([Resources declared in kfig](#resources-declared-in-kfig)), and the one a query names. Needs `scripts`. |
| `noScripts()` | As `--no-scripts`: a run that brings a script is refused, and the worker answers tasks only, which are [queries](#queries). The engine given to `scripts` then only says what the configuration is: its resources and the queries it keeps. |
| `secrets(Function<String, String>)` | Where the secrets of kfig's services are read: the secret's name (`orders.db_password`) gives its value, or null. Default: the environment variable named after it (`ORDERS_DB_PASSWORD`). |
| `log(Consumer<String>)` | Where the worker's own lines go (default: standard output). |
| `run()`, `stop()` | `run` waits until `stop`; `stop` drains for 30 seconds. |

A worker needs `scripts` or `task`, and may have both. A worker without `scripts` fails a
job that brings a script, with a message that says so. A worker without `task` answers the
two tasks every worker knows, `query` and `describe`, and fails any other; one with `task`
hands its `Task` every task, those two names included. The queries a worker keeps are those
of its engine's configuration file (`queries()` names them); a worker of tasks alone keeps
none.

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

srun has calls of its own (`POST /calls`): a script sent with the call, run by a worker of
the pool it names, for a caller who waits. A worker answers one the same way. Its script
sees the call's `request`, and in `context` `projectId`, `environment`, `caller`, `call`
(the call's name), `pool`, `worker` and `runId`.

## Resources declared in kfig

[kfig](https://kfig.dev) is the configuration service of the suite: one of its keys holds how
to reach a service in one environment. A call can name the resources its script needs by
their keys in kfig, so they need not be written into `bbrun.yaml` on every worker. Here a
call of srun's names two:

```json
{"pool": "dc1", "resources": {"db": "orders/db", "erp": "orders/erp_api"},
 "script": "db.query(\"select count(*) as n from orders\")\nreturn { \"rows\": response.body[0].n }"}
```

A worker takes resources from kfig only when it is started with kfig's API address, for the
same project and environment as srun's:

```bash
bbrun worker https://00042.srun.dev/acme/prd/api --pool dc1 --key-file /etc/bbrun/worker.key \
  --kfig https://00042.kfig.dev/acme/prd/api
```

```text
2026-12-04T10:12:07Z [dc1-worker-1] resources of kfig at https://00042.kfig.dev/acme/prd/api for the runs that name them; a database of kfig is only read
```

For each name of the call, in this order:

1. A name that `bbrun.yaml` declares is the worker's own. kfig is not asked for it: the
   machine's own file decides.
2. Without `--kfig` the call fails, and its error says to start the worker with it.
3. Otherwise the worker reads the key in kfig (`GET /values/<scope>/<key>`, with its own API
   key) and builds the resource for that call. The next call does not have it unless it
   names it too. A value read is used for 60 seconds before kfig is asked again; a read
   that failed is not kept, and the next call asks again.

The worker's key must be allowed to read the key in kfig: it holds the grant `CONFIG_LOOKUP`
beside `JOBS_WORK`, and when its client is limited to some scopes, the key's scope is one of
them. Without the grant the run fails with kfig's own words (`kfig refused the worker's key
for orders/db: The API key of … cannot look up configuration: add the grant CONFIG_LOOKUP to
the key in keybe`).

| In kfig | The script reaches |
| --- | --- |
| An HTTP service (`type: http`) | The service at its `url`: `erp.get("/stock/P100")`. Each call carries the `headers` of the value and, when it has `apiKeyHeader` and `apiKey`, that header. A call waits `timeoutMs` for its answer. A value with a `security` block (OAuth2 and the like) is refused: declare such a service in `bbrun.yaml`. |
| A database (`type: database`) | The database, read-only: `db.query("select …")`. Its fields are `engine`, `host`, `port`, `database`, `username`, `password` and `ssl`, as a real database of `bbrun.yaml` has them. The drivers of PostgreSQL, SQL Server and H2 come with bbrun; MySQL, MariaDB and Oracle need theirs in `libraries` of `bbrun.yaml`. |
| A mocked service, a queue, storage, a cache, a mail server, a setting | Nothing: the call fails and says which it is. A worker reaches real HTTP services and databases from kfig so far. |

**Secrets.** kfig never answers a secret, only its name: `{"$secret": "orders.db_password"}`.
The worker reads its value where it runs, from the environment variable named after it:
every character that is not a letter or a digit becomes `_`, in upper case, so
`orders.db_password` is `ORDERS_DB_PASSWORD`. A secret that is not set fails the call with
the variable's name. Scripts still read no environment variable: `env()` answers only what
`--allow-env` names.

**Read-only.** A database taken from kfig is only read:

- `execute` on it is refused, and so is a `query` whose statement changes rows (`insert`,
  `update`, `delete`…). The script fails there, with `sql resource 'db' is read-only`.
- Its connection is opened read-only (JDBC's `setReadOnly`). A database that enforces it,
  as PostgreSQL does, then refuses a write itself, also one hidden in a `select`. To the
  others it is a hint.
- When the script ends, well or not, what it did on that database is rolled back. Nothing
  is ever committed there.

A database of `bbrun.yaml` is committed when the script ends well, as before. To let
scripts write to a database, declare it in `bbrun.yaml`.

**Who decides what the worker reaches.** With `--kfig`, the members who may set values in
kfig for this environment choose, with those who write the scripts and the queries, which
addresses inside your network the worker calls, and which of the worker's environment
variables go there as secrets. So:

- start a worker with `--kfig` only where that is meant;
- give its process the variables its secrets need and no others;
- run it as an account, and from a machine, that reaches only what scripts may reach.

The worker's own API key is never given to a resource, whatever a value names.

When a resource cannot be given, the script does not start and the call fails with one of:

| The error | Means |
| --- | --- |
| `kfig has no <key> in this environment` | No such entry, or it has no value there. |
| `<key> is a setting in kfig, not a service` | The key holds text, a number or a list. |
| `<key> is mocked in this environment: a worker reaches real services only` | In this environment the key holds a mock. |
| `<key> is a <type> in kfig: a worker reaches HTTP services and databases from kfig so far` | A queue, storage, a cache or a mail server. |
| `<key>.<field> is the secret <secret>: set <VARIABLE> where the worker runs` | The variable is not set in the worker's process. |
| `kfig refused the worker's key for <key>: <kfig's words>` | The key is not valid there, or its client may not read that scope. |
| `kfig did not answer for <key>: <why>` | kfig was not reached, or was in trouble. |
| `The run names <name> as <key> in kfig and this worker takes nothing from kfig: …` | The worker was started without `--kfig`. |

These errors name the key, the field and the kind of service. None holds an address, a
user name or a secret's value. The run's log has one line for each resource named: its
name, its key in kfig and its kind (`db: orders/db of kfig, a database, read-only`).

## Queries

A script can do whatever its resources allow. Often much less is asked of a worker: how
many rows wait in a table, how old the newest one is, whether a service answers and what it
counts. A **query** is that and no more: one read of one resource, answered with numbers.

A query is a task: a job of kind `task`, which brings no script, with a payload that names
the task and holds the query.

```json
{"task": "query",
 "query": {"resource": "orders/db",
           "select": "select count(*) as rows, max(created_at) as newest from orders"}}
```

- A `select` reads a database with one SELECT statement, which returns one row. Every
  column of that row is a field of the answer, under the column's name.
- A `get` reads an HTTP service with one GET on a path of the service. Its `fields` name
  the values of the JSON answer that are kept, each with its `path` in the answer.
- No query says what type a field is. The value read says it: a number is a `number`, a
  date an `age`, the seconds from it to now.

### The report

The run ends `succeeded`, with a report as its outputs: the fields, in order, each with its
name, its type and its value.

```json
{"fields": [{"name": "rows", "type": "number", "value": 1200},
            {"name": "newest", "type": "age", "value": 312}]}
```

For a `select` the fields are the columns of the row, in the statement's order. For a `get`
the first field is always the `status` the service answered with, then the fields the query
names:

```json
{"fields": [{"name": "status", "type": "number", "value": 200},
            {"name": "depth", "type": "number", "value": 14}]}
```

A field whose resource had no value, a null column or nothing at the path, has no `value`:
`{"name": "newest", "type": "age"}`.

Nothing else of what was read leaves the worker: no text, no row, no body. A query that
cannot be answered ends the run `failed`, with one sentence as its error
([When a query fails](#when-a-query-fails)).

A query lives where its resource's configuration lives. There are two such places.

### A query written in the payload, on a resource of kfig

A query written outside the worker names its resource by its key in kfig:

```json
{"task": "query",
 "query": {"resource": "orders/db",
           "select": "select count(*) as rows, max(created_at) as newest from orders"}}
```

```json
{"task": "query",
 "query": {"resource": "orders/erp", "get": "/health",
           "fields": [{"name": "depth", "path": "queue.depth"}, {"name": "up"}]}}
```

A `select` has no `fields`: its columns are its fields, so name them in the statement
(`count(*) as rows`). A field of a `get` has its `name` and, when its value is not under
that name in the answer, its `path`. It has no `type`.

Only a worker started with `--kfig` answers one. It reads the key in kfig as it does for a
call ([Resources declared in kfig](#resources-declared-in-kfig)): with the same grant, the
same secrets from its own environment variables, the same 60 seconds, and the same refusal
of a mock or of another kind of service. A `select` needs a database there, a `get` an HTTP
service.

The `resource` of such a query is always a key of kfig. It is never looked for in
`bbrun.yaml`, whatever its name: what the worker's own file declares is reached through the
queries that file keeps, and no other way. Without `--kfig` the run fails with `This worker
reads no kfig (it was started without --kfig): it runs the queries it keeps, and no other`.

Whoever may write such a query learns, number by number, what the account of that database
can read. Give a database of kfig an account that reads only what may be measured.

### A query the worker keeps, on a resource of `bbrun.yaml`

`bbrun.yaml` keeps queries of its own, on its own resources, in `queries:`:

```yaml
defaultEnvironment: production
environments:
  production:
    resources:
      db:
        type: sql
        engine: postgresql
        host: db.internal
        database: orders
        username: reader
        password: "${DB_PASSWORD}"
      erp:
        baseUrl: "http://erp.internal:9000"
        auth: { type: bearer, token: "${ERP_TOKEN}" }

queries:
  orders_rows:
    resource: db            # a resource of this file
    select: select count(*) as rows, max(created_at) as newest from orders
  erp_health:
    resource: erp
    get: /health
    fields:
      depth: queue.depth    # where the value is in the answer
      up:                   # under its own name
```

Outside, such a query is only picked by its name:

```json
{"task": "query", "query": {"name": "orders_rows"}}
```

The statement, the path and the resource are the file's, and nothing is added to them from
outside: a query that brings anything beside its `name` is refused.

- A name is 1 to 64 lowercase letters, digits, `_` and `-`, starting with a letter.
- `resource` is a resource of the environment the worker runs in (`-e`): a database
  (`type: sql`) for a `select`, an HTTP service (one with a `baseUrl`) for a `get`.
- A `select` has no `fields`: its columns are its fields. Under a `get`, a field is written
  `name: path`, or `name:` alone when its value is under its own name in the HTTP answer.
- The queries of the file are those of every environment. An environment can have
  `queries:` of its own, beside its `resources:`: they add to the file's, and one of the
  same name replaces it.

The worker reads them when it starts. One that is not right (a resource the environment
lacks, both a `select` and a `get` or neither, a resource that is neither a database nor an
HTTP service, `fields` under a `select`) stops the worker there, with one sentence that
names the query. `--check` lists the queries it keeps, as the start does:

```text
2026-12-05T09:30:11Z [dc1-worker-1] queries of /etc/bbrun/bbrun.yaml (production): erp_health, orders_rows
```

### What a query reads

| | |
| --- | --- |
| `select` | One statement that starts with `select`, of at most 4,096 characters, with no `;` in it but the one that may end it. It returns exactly one row, of 1 to 16 columns. Each column is a field: its name is the column's name in lower case, so a column that is an expression is named in the statement (`count(*) as rows`), and no two columns have one name. |
| `get` | A path of the service, of at most 1,024 characters: it starts with `/` and has no scheme, no host and no `..` in it. The call carries what the service's configuration adds: its headers and credentials. The `status` is the first field whatever it is: a 503 is an answer. A field is read in the JSON body at its `path`, keys joined by dots, a number the position in a list (`items.0.count`); without a `path`, under its name. 0 to 16 fields. |
| A field's name | 1 to 40 lowercase letters, digits and `_`, starting with a letter; never `status` or `ms`. |
| `number` | A number as it is, a boolean as 1 or 0. In an HTTP answer every number is a `number`, also one that counts milliseconds since 1970. |
| `age` | The whole seconds from a date to now, never below 0. From a database: a date or a timestamp, read in the time zone of the worker's machine when it has none of its own. From an HTTP answer: ISO 8601 text (`2026-12-05T09:30:00Z`; UTC when it names no zone). |
| No value | The field has no `value`. A null column is an `age` when the column holds dates, a `number` otherwise. In an HTTP answer, a body that is not JSON, nothing at the path or a null there is a `number`. |
| Anything else | Fails the run: text, also text that reads as a number, a time of day, an object, a list. |
| How long | The run's `timeoutSeconds` is the limit of the read: the statement's timeout, or the wait for the HTTP answer. |

**Only read.** A query only reads its database, in the three ways a database of kfig is
only read, and the same for a database of `bbrun.yaml`: a statement that is not one SELECT
is refused before it runs; the connection is opened read-only; and what the statement did
all the same is rolled back.

The run's log says what was read and how it went, never the statement, the path or a value:

```text
db: orders/db of kfig, a database, read-only
query: 1 row, 2 fields
```

```text
erp_health: a query this worker keeps, of an HTTP service
query: GET answered 200, 2 fields
```

### What a worker says of itself

The other task a worker knows is `describe`:

```json
{"task": "describe"}
```

The run ends `succeeded`, with these outputs:

```json
{"version": "bbrun/1.6.0", "kfig": true,
 "queries": [{"name": "erp_health", "kind": "http"},
             {"name": "orders_rows", "kind": "database"}]}
```

| | |
| --- | --- |
| `version` | What the worker says it is, as srun shows it beside its name: `bbrun/` and the command's version, or what `version` was given in Java. |
| `kfig` | `true` for a worker started with `--kfig`: it answers a query written in the payload. |
| `queries` | The queries it keeps in its own `bbrun.yaml`, in the order of their names: each `name`, and as `kind` what it reads, `database` or `http`. Never a statement, a path, a resource's name or a field. |

A payload that names no task, or another, fails the run: `This worker knows the tasks query
and describe, and the run's payload names none: a task's payload names it, "task": "query"
or "task": "describe"`, or `This worker knows the tasks query and describe, not <name>`.

A worker given a `Task` in Java answers neither task itself: its `Task` gets every payload
([From Java](#from-java)).

### A worker that runs no script

Started with `--no-scripts`, a worker answers tasks and runs nothing else:

```bash
bbrun worker https://00042.srun.dev/acme/prd/api --pool dc1 --key-file /etc/bbrun/worker.key --no-scripts
```

```text
2026-12-05T09:30:11Z [dc1-worker-1] no scripts (--no-scripts): this worker answers tasks only (queries)
```

A run that brings a script fails with `This worker runs no script (it was started with
--no-scripts): it answers tasks only (queries)`. With `--no-scripts` and without `--kfig`,
what the worker reads inside your network is written in its own `bbrun.yaml`, statement by
statement and path by path: from outside, a query is picked by its name and nothing is
added to it.

### What never leaves the machine

- **Of an answer**: anything but its fields, each a name, a type and a number, the status of
  a `get` among them. A value that is text fails the run; it is not sent.
- **Of a failure**: the words of the database, which may quote a row. The run's error is
  one sentence of the worker's own: the SQLSTATE and the kind of error it stands for, or
  the kind of failure of a call, never the address it called.
- **Of a query the worker keeps**: its statement or its path, the name of its resource, and
  where that resource is. `describe` says its name and whether it reads a database or an
  HTTP service. Its report says the names of its fields, which for a `select` are the names
  of its columns. One failure says more: a column whose name no field takes is named as
  the database names it, cut to 40 characters (`count(*)`).

### When a query fails

| The error | Means |
| --- | --- |
| `This worker reads no kfig (it was started without --kfig): it runs the queries it keeps, and no other` | The query names a resource of kfig, and the worker was started without `--kfig`. |
| `This worker keeps no query <name>; it keeps: <names>` | No query of that name in the worker's `bbrun.yaml` (`it keeps none` when it has no query). |
| `The query has "<field>" beside its name: a query the worker keeps is asked by its name alone` | The query has a `name` and something else: a `select`, a `resource`, `fields`. |
| `The task is a query and brings none: …` | The payload names the task `query` and has no `query`. |
| `<key> is an HTTP service in kfig: a select reads a database`, `<key> is a database in kfig: a get reads an HTTP service` | The key is of the other kind. The other errors of a key are those of [Resources declared in kfig](#resources-declared-in-kfig). |
| `The query has a select that is not one SELECT statement: …` | It starts with another word (`it starts with DELETE`), or has a `;` in it. The statement is not read as SQL: a `;` inside a text of the statement is refused too. |
| `The query has fields beside its select: a select declares none, its columns are its fields` | A `select` with `fields`. |
| `The query has the field <field> with "type": a field has its name and its path, and takes its type from its value` | A field of a `get` with a `type`, or with anything but its `name` and its `path`. |
| `The query returned no row`, `The query returned more than one row: a query returns one` | A `select` returns exactly one row. |
| `The column <column> has no name a field takes: name it, like <column> as rows` | A column whose name is not a field's name: an expression nobody named, or a name with other characters. |
| `The column <name> has a name no field takes: an answer has its own <name>, so no field is named status or ms` | A column named `status` or `ms`. |
| `Two columns are named <name>` | Two columns of the row have one name, whatever its case. |
| `The query returned <n> columns: a query returns at most 16, each a field of its answer` | More than 16 columns. |
| `<field> is text: a field is a number or a date` | The value is text. |
| `<field> is neither a number nor a date: a field is a number or a date` | The value is a time of day, an object, a list or another kind the worker does not send. |
| `<key> refused the statement: … (SQLSTATE <code>)` | The database refused it: an error in the statement, a table, a column or a right the account lacks (`42…`), a value it could not compute or convert (`22…`). For a query the worker keeps, the sentence starts with `The database of <name>`. |
| `<key> could not be reached`, `<key> did not answer (<kind>)` | The database or the service was not reached. For a query the worker keeps: `The database of <name>`, `The service of <name>`. |
| `Ran past its timeout of <n>s` | The read took longer than the run's `timeoutSeconds`. |
| `This worker runs no script (it was started with --no-scripts): it answers tasks only (queries)` | The run brings a script, and the worker was started with `--no-scripts`. |

## What a script can do on the worker's machine

Scripts are written in srun, by the members who may change the project's jobs. On a
worker a script reaches:

- the resources of the chosen environment of `bbrun.yaml`, with their credentials;
- with `--kfig`, the HTTP services and databases a call names by their keys in kfig
  ([Resources declared in kfig](#resources-declared-in-kfig)): the databases read-only;
- the files under `--allow-files`, and the variables of `--allow-env`: by default none.

It cannot read another file (`bbrun.yaml` and the key file included: the worker refuses a
folder that holds them), read another environment variable, or run a program. Note that if
the worker has any HTTP resource, a script can still pass a full URL (such as
`api.get("https://…")`) — bbrun strips the resource's credentials and headers (its configured
`auth`, `headers`, and `authenticate(...)`) for any address off the resource's own origin
(same scheme, host and port), but still sends the request (so it is not a network firewall).
List only the resources jobs need, with accounts that can do only what jobs need, and run
the worker on a machine or network that can reach only what scripts may reach. With
`--kfig`, a script can also reach the services declared in kfig that a call names.

A worker started with `--no-scripts` runs no script at all: it answers tasks, which are
[queries](#queries), each one read answered with numbers.

## What leaves the network

Everything the worker sends goes to srun's address, and with `--kfig` to kfig's, with the
key in the `X-API-Key` header:

| Sent | When | Holds |
| --- | --- | --- |
| `POST /runs/next` | all the time | The worker's name, pool, zone and version. |
| `POST /runs/{id}/logs` | while a run runs | The run's log: what the script prints, its goals and steps, each call to a resource (name, operation, path, status, time; not bodies, not headers), and when it fails, bbrun's account of the failure. One such call stays open to hear a cancel at once. |
| `POST /runs/{id}/done` | at the end | `succeeded` or `failed`, a one-line summary, the value returned (64 KiB at most; 1 MiB for a call), the error, and the status and headers the script set. For a query: its report, the names, types and numbers of its fields, or one sentence of error. For `describe`: the worker's version, whether it reads kfig, and the names and kinds of the queries it keeps. |
| `GET /values/<scope>/<key>`, to kfig | with `--kfig`, when a call names a resource the worker does not have, or a query names one; a key that was read is not asked again for a minute | The key's name and the worker's key, nothing else. |
| `DELETE /workers/<name>` | on stop (`SIGTERM` or `Worker.stop()`) | The worker's name in the path and the worker's key, so srun stops handing it runs and answers open `POST /runs/next` calls with `[]`. |

The script decides what leaves: what it prints or returns is kept by srun and shown to
the project's members. Paths are logged, so keep secrets out of paths and query strings.
A query decides nothing: of what it read, its fields leave, each a name, a type and a number
([What never leaves the machine](#what-never-leaves-the-machine)).
The worker itself never sends `bbrun.yaml`, the key file, addresses, credentials, files
or environment variables. One thing to know: when a call to a resource cannot be made (the
host is not found, the connection is refused), bbrun's account of the failure names the
address it called, and that account is the run's error.

## How a run goes wrong

| What happens | The run |
| --- | --- |
| A false `assert`, an error, an unknown resource | `failed`, with the error |
| A call names a resource the worker cannot give it (not in kfig, mocked there, a secret not set…) | `failed`, with words that say which; the script does not start |
| A query cannot be answered (the worker keeps none of that name, the read fails, a value is neither a number nor a date) | `failed`, with one sentence ([When a query fails](#when-a-query-fails)) |
| A task's payload names no task, or one the worker does not know | `failed`, with a sentence that names the two it knows ([What a worker says of itself](#what-a-worker-says-of-itself)) |
| The script runs past the job's `timeoutSeconds` | interrupted; `failed` |
| A member cancels the run in srun | interrupted within about a second; stays `cancelled` |
| The worker dies | srun marks it `timed_out` after a minute and retries it when the job has retries: a script should be safe to run twice |
| srun cannot be reached | log lines wait on the worker (the latest 5,000) and go with the next call that succeeds |
