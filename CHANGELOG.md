# Changes

## 1.6.0

- **`IntegrationEngine.Builder.memory(bytes)`** limits what a script holds at a time: past it the
  script fails, `Out of memory at line 12: a script holds at most 64 MiB`, before the value is made.
  A host that runs scripts of others needs it: five lines filled any heap
  ([embedding](doc/embedding.md#how-much-memory-a-script-may-take)). Without it nothing changes.
  `new LogCollector(lines, characters)` limits the log it keeps.
- **A stopped script ends inside a loop with nothing in it**, and a loop up to the largest number,
  2147483647, ends: it started over from the smallest, for good.
  It also ends in the middle of one long search, comparison or expression.
- **A search takes as long as its texts are**: `contains`, `indexOf`, `replace` and `split` looked for a
  long text at every character of a longer one, a million in three million for minutes.
- **A failure always says what failed.** A list that got items inside the `for` that goes through it
  ended the script as a success without a value; it fails now, and says to go through a copy.
- **A script nested too deep to read, or to run, fails as any other**, after its cleanups.
- **What the parser learns of scripts has an end**: a process that reads scripts of others kept it all,
  and one script of 15,000 characters, calls inside calls of every kind, filled its memory. That one is
  refused, and reading stops when the thread is interrupted.
- **`toUpperCase()` and `toLowerCase()` take as long as the text is**: a million `ß`, or `Σ`, took minutes.
- `randomString()` of a length below 0 says so.
- **`-`, `*` and `/` on anything but numbers fail the script with what they were given**, as `+`
  does: `null - 1` says `- subtracts numbers, not null and long`. They answered `null`, and the
  script went on until a later line failed on it. A script that relied on that `null` now stops.
- **An object's key in quotes is a string like any other**: its `${expression}`s are filled in and
  its escapes resolved, so `{"line-${i}": v}` makes the key `line-2`. `\${` keeps a `${` as it is.
- **A duration is read at once, however long its text**: `timeout(...)` given a number and tens of
  thousands of spaces kept a processor busy for seconds.
- **The header a service answers 401 with is read once**, however long, by `authenticate(r, {"type": "oauth"})`.

## 1.5.1

- **CLI help fixes**: corrected `bbrun load --max-in-flight` default from `10000` to `1000`, noted skipped `mocks/` folders and included files in `bbrun run --help`, used org-prefixed example URLs in `bbrun worker --help`, and tightened load wording (`runs per second`).
- **Docs, examples, and metadata**: updated POM `organizationUrl` to `https://strims.com`, replaced the removed `integer` rule in `examples/reference/domain.json` with `Integer`, added install instructions to `README.md`, and corrected examples and tables across `doc/`.

## 1.5.0

### Strings

- **A `${` that is never closed is a syntax error**, named with its line: `"${env("X")}"`,
  whose inner `"` ends the string, used to run on as the text `${env(` and a stray name. Text
  writes `\${`. A script that kept an unclosed `${` as text now fails to parse.
- **`a ? b : c`** is told that bbrun has none: write `if`/`else`.
- **`+` between a string and a list or an object writes it as JSON**, as `print` and `${}` do:
  `"x" + ["a", null]` is `x["a",null]`, and was `x[a, null]`.

### Load tests by rate

- **`bbrun load --rate 100,200,400 --step 60s`** starts runs at fixed rates, step after step,
  each run on time whatever the others are doing, and times it from when it was due. Before
  each step the rate climbs from the previous step's for `--warm-up` (10 s), not counted, so
  that a step does not time the connections it opens. The
  steps stop at the first that is the limit: failed runs above `--max-failed` (1 %), a p99
  above `--max-p99` (1 s), more than 1 % of attempted runs not started because `--max-in-flight` (1000) were out, or
  fewer than 90 % of the rate ended. The summary gives the highest rate held and why the
  next was not; `--out` writes each step. Exit 0 when every step held, 1 when one was the
  limit.
- **`--setup <script>`** runs once before the test: its variables and credentials are what
  every run starts from; its `cleanup` blocks run once at the end, also after Ctrl-C. A
  failed setup stops the test, cleans up and exits 2.
- **The runs share their connections**, as a program does: a load test no longer opens new
  connections, and parses the script again, for every run. Each run keeps its own
  variables and credentials.

### `authenticate(r, {"type": "oauth"})`

- Opens a browser to sign in for a service that answers 401 with where to sign in (OAuth 2.1
  with RFC 9728, RFC 8414 and RFC 7591, as MCP servers do): PKCE, a `resource`, a loopback
  address for the answer. The token is kept while bbrun runs and renewed with the refresh
  token when refused. `clientId`, `clientName` and `scope` are optional.

### Suites and cleanups

- **A folder run leaves out the files its scripts include**, wherever they are kept: a
  helper in `lib/` no longer runs as a script of its own and counts in the summary. Files
  and folders starting with `_` stay left out as before.
- **The log says each `cleanup` block as it runs** (`CLEAN cleanup of journey.bbrun line
  12`), so a block that ran with a variable still unset (it sees the variables of the
  moment it was registered) shows in the log.

## 1.4.0

The worker answers questions asked from outside, inside your network, without running a
script. Everything is described in [doc/worker.md](doc/worker.md).

### Tasks: a worker answers a query

- A run that brings no script is a **task**. The worker knows two, named by the payload's
  `task`: `query` and `describe`. A `Task` given from Java still gets every other payload.
- **`query`** makes one read of one resource and answers with a **report**:
  `{"fields": [{"name", "type", "value"}]}`. A field is a `number`, or an `age` (the seconds
  since a date). Nothing declares the fields: a SELECT's columns are the fields, and their
  types are found from the values. Text, rows and bodies never leave the machine.
- A query is **written in the payload**, on a resource of kfig (only with `--kfig`):
  `{"resource", "select"}` for a database (one SELECT that returns one row), or
  `{"resource", "get", "fields": [{"name", "path"}]}` for an HTTP service (the status is
  the first field, then the numbers read from the JSON answer).
- Or the worker **keeps** it: `queries:` in `bbrun.yaml`, at the top or per environment,
  each with `resource` and `select` or `get`. The payload then only names it: `{"name"}`.
  The statement never leaves the machine.
- **`describe`** says what the worker answers: its version, whether it reads kfig, and the
  names and kinds of the queries it keeps.
- A query that fails says why in one sentence of the worker's own, never in the database's
  words: an unnamed column, a column of text, more than one row, a statement that is not
  one SELECT, a query the worker does not keep.

### `bbrun worker`

- **`--kfig <address>`**: resources come from kfig, for the worker's own environment. A
  call names them by their keys; `bbrun.yaml` wins over kfig; a value is kept 60 seconds; a
  database from kfig is only read; a secret is read from the worker's own environment.
  The worker's key then needs `CONFIG_LOOKUP` beside `JOBS_WORK`.
- **`--no-scripts`**: the worker runs no script, from anyone. It answers tasks only.
- **Stopping**: on `SIGTERM` the worker tells srun that it stops
  (`DELETE /workers/<name>`), so no run is handed to an instance that is gone. An srun that
  does not know the call is left alone.

### From Java

- `IntegrationEngine.execute(script, request, context, output, resources)` runs a script
  with resources of that run only, beside the engine's own; `hasResource(name)` tells
  whether a name is taken.
- `ResourceDefinition.asReadOnly()`: a database scripts only read. A statement that changes
  rows is refused, and its work is rolled back at the end of the run.
- `Worker.Builder`: `kfig(address)` and `noScripts()`.
