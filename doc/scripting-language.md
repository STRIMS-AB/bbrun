# bbrun scripting language

BBRun is a small, domain-specific scripting language for integration testing and
automation against resource abstractions with optional DRef model validation.
A script is a sequence of statements. Semicolons are optional; newlines are not
significant.

```bbrun
// comments use // or /* ... */

let id = "cus_" + randomString(6)                // variable declaration
print "creating customer " + id
```

## Running a script

```bash
bbrun flow.bbrun --env local -c bbrun.yaml        # run a script
bbrun run scenarios/ -c scenarios/bbrun.yaml      # run every .bbrun file of a folder, as a suite
bbrun run a.bbrun b.bbrun other/                  # several files and folders
bbrun flow.bbrun --env local --verbose            # more output
bbrun flow.bbrun --env local --json               # machine-readable result
bbrun run scenarios/ --log-dir logs               # also one log file per script, in logs/
bbrun models -c bbrun.yaml                        # list DRef models
bbrun envs -c bbrun.yaml                          # list environments/resources
```

Every script reports a `SUCCESS`/`FAILED` summary with assertion counts, the
number of requests performed and its steps. `print` output goes to the console.

A script's calls run one after another, never two at the same time; an open
[WebSocket](#websockets) keeps receiving meanwhile. To make calls at the same time,
`bbrun load script.bbrun --users 20 --duration 30s` runs the script as twenty users at once.

Given folders, or more than one file, `bbrun run` runs a suite: each script in
name order (in a folder, files and folders whose name starts with `_` are left
out: keep included files there; so is a folder named `mocks`, whose scripts answer
a mock's routes, and any file of the folder that a script of the run includes),
each in a fresh context, then a summary with one
`PASS`/`FAIL` line per script (its steps passed, its first failure) and the totals.
The exit status is 0 only when every script passed. Without `-c`, the config is
`bbrun.yaml` (or `.yml`, `.json`) in the current folder, else next to the first
script or in a folder above it.

### The log

Every run writes a log, line by line as it happens:

| Level | Line |
| --- | --- |
| `GOAL` | a `goal` |
| `STEP` | a `step` starts (its name) |
| `INFO` | a `print` |
| `WARN` | a failed `warn`; a cleanup that failed after the script had failed |
| `CALL` | a resource or host service call and its answer: `shopApi.post /orders → 201 (12 ms)` |
| `CLEAN` | a `cleanup` block starts, and where it was registered: `cleanup of journey.bbrun line 12` |
| `DONE` | last, when the script passed: `passed in 120 ms · 12 assertions · 5 requests` |
| `ERROR` | last, when it failed: the failure with its diagnostics (step, line, value found, last response) |

The console shows the goals, steps, prints and warnings (`CALL` lines with
`--verbose`). To keep the whole log, name a folder in the config:

```yaml
logging:
  dir: logs        # relative to the config file
```

or pass `--log-dir <folder>` (which wins over the config). The CLI then writes one
file per script there, `2026-11-06_11-30-02_checkout.log`, each line
`2026-11-06 11:30:02.114 CALL  shopApi.post /orders → 201 (12 ms)`, flushed as
it is written (`tail -f` follows a run), and prints its path after the result.

A host that embeds bbrun chooses where the log goes: it passes a `ScriptOutput`
to `execute` — a lambda, `FileLog` (a file), `LogCollector` (kept in memory) or
`ScriptOutput.both(...)` to send to several. A `LogCollector` writes no file: the
host reads `entries()` for its report when the script ends, and while it runs,
`after(seq, limit)` for the lines after the last one it has shown (each line has
its `seq`, from 1, and its time), so a dashboard console can show the latest
lines live; `await(seq, timeout)` waits for the next one. It keeps the 10,000
latest lines (`dropped()` counts the older ones).

## Values

| Value     | Examples                         |
| --------- | -------------------------------- |
| Number    | `42`, `-1`, `3.14` (integers and doubles) |
| String    | `"double quoted"`, `'single quoted'`; escapes `\n`, `\t`, `\r`, `\"`, `\'`, `\\`; `${expression}` inside is filled in (see [Strings](#strings-and-expressions-inside-them)) |
| Boolean   | `true`, `false`                  |
| Null      | `null`                           |
| Object    | `{ "id": "pi_1", "amount": 100 }` |
| Array     | `["a", "b", "c"]`, `[1, 2, 3]`    |
| Response  | result of any resource call, see [Response](#response) |
| Bytes     | a file's or a decoded text's raw bytes: `bytes("logo.png")`, see [Bytes](#bytes-files-that-are-not-text) |
| WebSocket | an open socket: `api.websocket("/path")`, see [WebSockets](#websockets) |
| Resource  | a configured resource's name: `shopApi`; held in a variable or passed to a function, its calls still go to it (see [Functions](#functions)) |

Numbers are stored as Java `long` when whole and `double` otherwise; arithmetic
follows Java semantics (`5 / 2` is `2.5`, `5 == 5.0` is `true`).

Objects and arrays are JSON-ish: object keys may be quoted strings (`"key"`) or unquoted
identifiers (including keywords such as `to`), values are expressions. Trailing commas are
allowed.

### Strings and expressions inside them

Every string fills in its `${expression}`s, wherever it is written: a call's path, a `let`,
an object's key or value, a `print`, an assertion's message.

```bbrun
let path = "/orders/${order.id}/items"
print "${items.length} items, ${total * 1.2} with tax"
let note = {"text": "order ${order.id} is ${order.status}"}
```

Inside the braces goes any expression. A string is filled in with its text, a number or
boolean as written, an object or list as JSON, and `null` as nothing. Inside a `"..."`
string, write the expression's own strings with single quotes (`"${find(items, 'sku', 'a1').qty}"`),
as a `"` ends the string. `\${` keeps a `${` as it is: `"\${id}"` is the text `${id}`. A
`${` that is never closed is a syntax error: in `"${env("X")}"` the inner `"` ends the string
at `"${env("`, which the error names.

## Variables

Declared with `let`; names are `[a-zA-Z_][a-zA-Z0-9_]*`. `name = value` sets a
variable again (as `let` does), and a `let` of a name that exists declares it anew,
which is how a loop keeps what it found:

```bbrun
let found = null
for user in users {
    if user.email == "ana@example.com" {
        let found = user
        break
    }
}
```

```bbrun
let name = "Sarah"
let count = 3
let meta = { "tags": ["a", "b"], "nested": { "x": 1 } }
```

There is no block scope: variables are visible from the point of declaration onward,
in a step and after it. A [function](#functions) is the exception: its parameters and
what it declares are its own. A name never declared is `null`, with no error: an included
file gives a default with `if keyClient == null { let keyClient = "web" }`, and a misspelt
name is `null` too, so it fails where it is used, not where it was misspelt.

#### Setting a field or an item

`=` also sets a field of an object or an item of a list, at any depth:

```bbrun
let order = {"status": "new", "items": [{"sku": "a1", "qty": 1}]}
order.status = "paid"
order.items[0].qty = 3
order.items[1] = {"sku": "b2", "qty": 1}   // the index after the last adds an item
order["gift note"] = "Happy birthday"
response.body.total = 0                    // a response's body is an object like any other
```

The variable must exist (`let order = {}` first), and so must each object on the way:
`order.address.city = "Berlin"` fails while `order.address` is `null`. An index past the
next one fails. Objects are shared, not copied: after `let copy = order`, setting
`copy.status` changes `order` too; `let copy = order + {}` is a copy (one level deep).

## Operators & expressions

Precedence, highest first:

| Precedence | Operands / operators                        |
| ---------- | ------------------------------------------- |
| primary    | literals, identifiers, `(expr)`, object/array literals |
| call       | `resource.get("path")`, `fn(...)`, `obj.method(...)` |
| member     | `obj.member`, `obj[index]`                  |
| `*` `/`    | multiplication, division                    |
| `+` `-`    | addition / string or list concatenation, subtraction |
| relational | `== != < > <= >=`                          |
| `matches`  | `expr matches ModelName`                    |
| contains   | `expr contains item`, `expr not contains item` |
| `not`      | unary `not expr`                            |
| `and` `or` | boolean operators, short-circuit (`and` binds tighter) |

#### Joining lists

`list + list` is a new list with both, in order: `let seen = seen + [id]` keeps a list
growing in a loop. `+` adds numbers and joins strings (a string on either side), lists or objects;
anything else (`[1] + 2`, `null + 1`) fails the script with what it was given. `-`, `*` and `/`
take numbers only, and fail the same way (`{"a": 1} - {"a": null}`, `null - 1`).

#### Merging objects

`object + object` is a new object with the left's fields, then the right's over them
(one level deep); neither side changes. A form that differs from another in a few fields:

```bbrun
let base = {"currency": "EUR", "customer": me.id}
customersApi.post("/orders", base + {"amount": 1250})
customersApi.post("/orders", base + {"amount": 0, "currency": "SEK"})
```

#### String concatenation

```bbrun
print "customer " + id + " has " + orderCount + " orders"
```

Numbers compare numerically; `==`/`!=` compare values (`1 == 1.0` is `true`), lists
element by element and objects key by key, so a JSON answer compares with a literal:
`assert response.body.ids == [1, 2]`. `contains` finds an element in a list (by the same
equality), a key in an object, or a part of a string.
`<`/`>`/`<=`/`>=` also work on strings (lexicographic).

Truthiness: `false`, `null`, `0`, empty string, and empty collections are falsy;
everything else is truthy. `not`, `and`, `or` and condition contexts use it.

`and` and `or` short-circuit, wherever they are written (`assert`, `if`, `let`, a
function's argument): the right side is evaluated only when the left side does not decide.
`assert summary == null or summary.contains("timeout")` is safe when `summary` is `null`, and
so is `if order != null and order.total > 0`. Both give `true` or `false`.

There is no ternary operator (`a ? b : c`): use `if`/`else`. There are no regular
expressions: `matches` checks a value against a model, and the string methods below
(`contains`, `startsWith`, `endsWith`, `indexOf`, `split`, `replace`) work on plain text.

### Member access & indexing

```bbrun
print employee.name                // object key
print employees.length             // array/list size
print employees[0]                 // element at index
print "hello".length               // 5, the same as "hello".length()
print "HELLO".toLowerCase()        // "hello"
print "  x  ".trim()               // "x"
```

- `obj.member` reads a key on an object, `length`/`size` on a list, or `length`
  on a string.
- `obj[index]` indexes a list by integer or an object by key.
- String methods: `.toLowerCase()`, `.toUpperCase()`, `.trim()`, `.length()`,
  `.startsWith(s)`, `.endsWith(s)`, `.contains(s)`, `.indexOf(s)`, `.replace(a, b)`,
  `.split(separator)`, `.substring(from [, to])`. Another method is an error.
- List methods: `.length()`, `.size()`, `.contains(x)`, `.indexOf(x)` (`-1` when absent).
  `contains` and `indexOf` compare as `==` does (`[1, 2].contains(2.0)`,
  `[{"id": 1}].contains({"id": 1})`); `names.contains("x")` is the same as the operator
  `names contains "x"`. Another method is an error. Joining (`+`) and the built-ins `pluck`,
  `find`, `keys` cover the rest.

### Built-in functions

| Function | Description |
| -------- | ----------- |
| `uuid()` | random UUID string |
| `now()` | current epoch millis |
| `random()` | random `double` in `[0,1)` |
| `random(max)` | random integer in `[0, max)` |
| `randomString(len)` | random alphanumeric string of `len` chars (default 8) |
| `env(name)` / `env(name, default)` | environment variable or default |
| `sleep(ms)` | waits; with `for` and `break`, polls until something happened |
| `authenticate(resource, auth)` | sends credentials with every later call to `resource` (see below) |
| `headers({...})` | headers for one call, passed as an argument of the call |
| `form({...})` | a URL-encoded form body (`application/x-www-form-urlencoded`) |
| `file(path [, contentType])` | a text file as the body, its content type from its extension |
| `bytes(path [, contentType])` | a file's raw bytes as the body (an image, a PDF), its content type from its extension; see [Bytes](#bytes-files-that-are-not-text) |
| `base64Bytes(text [, contentType])` | the bytes a base64 text holds, as a body (`response.bytes` of a download, sent again) |
| `unzip(bytes)` | a zip's files by name, each as text: `unzip(response.bytes)["data/orders.json"]` (`response.bytes` or `bytes(path)`; 64 MiB at most) |
| `timeout(ms)` | how long one call may wait for its answer, passed as an argument of the call: `timeout(40000)` or `timeout("40s")` |
| `readText(path)`, `readJson(path)`, `readCsv(path)` | a file's text, its JSON, or its CSV rows (lists of string cells; quoted cells may hold commas, quotes and line breaks) |
| `parseJson(text)`, `toJson(value)` | JSON text to a value, and back |
| `keys(object)` | an object's keys |
| `pluck(list, field)` | the `field` of each object of a list |
| `find(list, field, value)` | the first object of a list whose `field` equals `value`, or `null` |
| `urlParam(url, name)` | a query parameter of a URL, decoded (`urlParam(response.headers.location, "code")`) |
| `urlEncode(text)` | `text` encoded for a URL path or query |
| `base64Encode(text)`, `base64Decode(text)` | Base64 (either alphabet, padding optional, when decoding) |
| `jwtClaims(token)` | the claims of a JWT, not verified |
| `sha256Hex(text)` | the SHA-256 of the text's UTF-8 bytes, in hex; of bytes (`bytes(...)`), of the bytes themselves |
| `es256KeyPair()` | a new P-256 key pair: `privateKey` (PKCS#8 PEM), `publicKey` (X.509 PEM), and the public point base64url as `x`, `y` (a JWK's) and `point` (uncompressed, `04 ‖ x ‖ y`) |
| `es256Sign(privateKey, text)` | ECDSA P-256 with SHA-256 of the text, as `r ‖ s` (64 bytes, JWS's ES256), base64url without padding: a request a device or a webhook signs |

| `respond(status, body)` / `respond(status, body, headers)` | **mock handler scripts only**: sets the mock response (see below); `return <expr>` is the simpler status-200 form |

Paths given to `file`, `bytes`, `readText`, `readJson`, `readCsv` and `include` are relative
to the folder of the script that names them. An unknown function is an error. A Java host may
limit what `env` answers and where files are read from, or turn files off
([embedding](embedding.md#scripts-the-host-did-not-write)).

## Statements

### Resource dispatch

Dot form targets an explicit resource by name — every resource call requires a
resource:

```bbrun
customersApi.post("/customers", customer)
paymentsApi.get("/payments/${payment.id}")
assert response.status == 201
```

On **HTTP/mock** resources the operation is a REST verb: `get`, `post`, `put`,
`patch`, `delete`. Operation names are **not reserved words** — a method call on
a configured resource dispatches to that resource's handler, so each resource
type can define its own vocabulary (see "Non-HTTP resources" below).

Bare verb requests target a resource explicitly (an optional `to` clause carries
the body for `post`/`put`/`patch`):

```bbrun
post bulk to customersApi."/customers/bulk"
get customersApi."/customers/${id}"
delete ordersApi."/orders/o_y"
```

Paths are real wire paths. Quote them and use `${...}` for interpolation:

```bbrun
paymentsApi.get("/services/partners/${partnerId}/balances/${currency}")
paymentsApi.get("/orders/${order.items[0].id}")
```

`${...}` takes any expression (`${order.items[0].id}`, `${page + 1}`); a missing member
or an index out of range is empty. It works in every string, not only in a call
([Strings](#strings-and-expressions-inside-them)).

A path may also be a whole address, `https://...`: the call goes there, as an answer
handed it (a `Location`, a download address, a next page). The resource's credentials (its
configured `auth` and `headers`, and what `authenticate` set) go with it only when the
address is on the resource's own origin (same scheme, host and port); the call's own
`headers({...})` go wherever it goes.

```bbrun
files.put("/files/logo.png", bytes("logo.png"))
let address = response.body.publicUrl            // https://cdn.example.com/...
files.get(address)                              // no credentials: another origin
```

#### Non-HTTP resources

A `file` resource reads and writes a local folder on disk (`dir`). `queue` and `email`
resources run in-process by default (an in-memory queue and an in-memory outbox), or connect
to a real broker or mail server when given an `engine` and a connector library. A `sql` resource is
a real database when the environment names its `engine` (`postgresql`, `mysql`,
`mariadb`, `sqlserver`, `oracle`, `h2`) with `host`, `port` and `database`, and an
embedded H2 database made from `data` when it does not. All arguments are evaluated
(string arguments get `${expr}` interpolation); all operations return a `response`
whose body you can inspect or assert on.

A `file` resource is a folder, named by its `dir` (required) in the configuration, relative
to the configuration file (or absolute); the folder is made when missing, and every path a
script gives stays inside it:

```yaml
resources:
  labFiles: { type: file, dir: "secrets" }   # <folder of bbrun.yaml>/secrets
```

```bbrun
// file — paths are relative to the resource's `dir`
let doc = fileStore.get("reports/daily.json")     // {exists, content, error}
fileStore.put("reports/daily.json", { "day": "…" }) // persists JSON (or raw text)
assert fileStore.list("reports").length == 1       // array of {path, type, size}
fileStore.delete("reports/daily.json")             // status 200; body {deleted, path}

// sql — values through ? marks, never into the SQL text
let rows = ordersDb.query("select * from orders where status = ?", ["pending"])
let byTotal = ordersDb.query("select * from orders order by total desc limit 2")
let res = ordersDb.execute("insert into orders (id, status) values (?, ?)", ["ord_9", "pending"])
assert res.affectedRows == 1
// a script run as a function: one transaction per database, committed when it ends well

// queue — in-memory FIFO, shared per resource name for a run
jobsQueue.send({ "job": "invoice_1550", "amount": 1550 })
let job = jobsQueue.receive()      // payload (response.body), or null when empty
assert response.status == 200      // 200 with a payload, 204 when empty
jobsQueue.peek()                   // next head without consuming

// email — in-memory outbox sink, `from` defaults to the config `from`
let ack = mailSender.send({ to: "ops@example.com", subject: "Daily report ready", body: "…" })
assert ack.accepted == true
assert mailSender.outbox()[0].subject == "Daily report ready"
```

Without an `engine`, a `sql` resource runs an in-memory embedded H2 database created from
`data` (each table's columns come from its first row) and discarded when the run ends. It
speaks H2's SQL, which is close to standard SQL; statements specific to another engine run
only on that engine. `query` refuses statements that change rows (unless they return rows,
such as `insert … returning`), and `execute` refuses `select` and other row-returning
statements. Unknown operations and unknown table `select`s fail loudly.

### Typed declaration

Assigns the result of an expression to a typed variable. When the right-hand
side is a call to a resource that declares a mapping for that model, the engine
dispatches, maps the raw response into the model, validates it, and binds the
variable — all implicitly. The statement fails if mapping or validation fails.

```bbrun
PaymentIntent created = paymentsApi.post("/payments", foreignPayment)
PaymentIntent[] payments = paymentsApi.get("/payments")     // array of mapped models
```

### `map`

Explicitly maps a value using a named DRef mapping:

```bbrun
map response.body using "Stripe PaymentIntent" as paymentIntent
```

### `validate` and `matches`

`validate` halts execution with a detailed error when DRef constraint checking
fails; `matches` is the boolean expression form for branching. Violations of a
`warnOnly` constraint are reported but never fail a validation.

```bbrun
validate newCustomer as Customer
let ok = paymentIntent matches PaymentIntent
if response.body matches PaymentIntent {
    print "valid"
}
```

For a resource that declares a mapping to a model, validating/matching its
**raw** `response.body` against that model applies the mapping first (implicit
mapping).

### `assert` and `warn`

```bbrun
assert response.status == 201                    // hard failure if false
assert response.body.amount > 0 : "amount must be positive"
warn  response.body.amount < 10000               // warning if false, script continues
```

The message after `:` is any expression, evaluated only when the assertion fails:
`assert left == 0 : left + " messages left, of " + sent` or `: "${left} left"`. The same
holds for `warn`.

A failed assertion says what failed: its message (or `Assertion failed`), the line
and the expression as written, the value found for a comparison, and the last
response: `amount must be positive (line 2: response.body.amount > 0); got -5; last
response 201 {...}`.

### Scenarios: `goal`, `step`, `cleanup`, `include`

A script written as a scenario states its goal, then its flow as named steps:

```bbrun
goal "A user uploads a file and reads its content through an API"
goal "Noah uploads stores.csv, maps it to a type, publishes it; the portal reads it with its key"

include "../_lib/sign-in.bbrun"                 // another script, run here, in the same context

step "Noah uploads the file" {
    files.post("/files", { "name": "stores.csv", "rows": readCsv("fixtures/stores.csv") })
    let fileId = response.body.id
    cleanup {                                   // runs when the script ends, passed or failed
        files.delete("/files/${fileId}")
    }
    assert response.status == 201
}
step "The portal reads it" {
    portal.get("/stores?City=Berlin")
    assert response.body.total == 1
}
```

- `goal "text"` records what the script is for (any number; general, then detailed).
  Goals are printed and kept in the result.
- `step "name" { ... }` runs a block as one named part of the flow. A failure inside
  fails the script as `Step "name" failed: <why>`, and the steps that ran are listed
  in the result, passed or failed. Variables declared in a step stay visible after it.
- `cleanup { ... }` registers a block that runs when the script ends, whether it passed
  or failed, the last registered first. It runs with the variables (and the
  credentials set by `authenticate`) of the moment it was registered, so register it
  right after making what it removes: a variable set after that is not seen, and a
  block registered at the top that tests it finds it unset. The log says each block as it
  runs (`CLEAN cleanup of journey.bbrun line 12`). A failed cleanup fails a script that
  passed; after a failure it is only a warning.
- `include "path"` runs another script file here, in the same context: its variables,
  credentials and cleanups become the script's. The path is relative to the including
  file; an included file's own paths are relative to it.

### Credentials and request options

`authenticate(resource, auth)` sends credentials with every later call to that
resource, in place of the configured `auth`, until another `authenticate`. `auth` has
the shape of the configuration's: `{"type": "bearer", "token": t}`, `{"type": "apikey",
"headerName": "X-API-Key", "headerValue": k}`, `{"type": "basic", "username": u,
"password": p}`, `{"type": "headers", "headers": {...}}`, `{"type": "oauth"}`, or `{"type": "none"}`. A
script that signs in can so use the token it got:

```bbrun
signIn.post("/login", form({ "email": "ana@example.com", "password": env("PASSWORD") }))
assert response.status == 302                    // redirects are answered, not followed
api.post("/token", { "code": urlParam(response.headers.location, "code") })
authenticate(api, { "type": "bearer", "token": response.body.accessToken })
api.get("/me")
```

`{"type": "oauth"}` opens a browser to sign in, for a service that says where (OAuth 2.1, as
for an MCP server): the first call it answers 401 with `WWW-Authenticate` opens the sign-in
page, and the call goes again with the token it received. bbrun finds the authorization server
(RFC 9728, RFC 8414), registers a client (RFC 7591) unless `clientId` names one, signs in
with PKCE and a `resource`, and keeps the token while it runs, renewed when refused.
`clientName` names the client registered; `scope` asks for a scope.

```bbrun
authenticate(mcp, { "type": "oauth", "clientName": "load test" })
mcp.post("/", { "jsonrpc": "2.0", "id": 1, "method": "tools/list" })
```

Arguments of an HTTP call after the path are its body and its options, in any order:
`headers({...})` adds headers to that call only (they win over the resource's),
`timeout(ms)` sets how long it may wait, and a body made by `form({...})`, `file(path)`
or `bytes(path)` is sent as it is, with its content type. Any other body is sent as JSON.

```bbrun
assets.post("/upload?key=logo.svg", file("fixtures/logo.svg"))
assets.get("/files/logo.svg", headers({ "Accept-Language": "de", "If-None-Match": etag }))
metrics.get("/points?waitSeconds=30", timeout(40000))
```

Response header names are case-insensitive: `response.headers.location`,
`response.headers["content-type"]`. `response.headers` has a header's first value;
`response.headerValues` has all of them, as a list: `response.headerValues["set-cookie"]`.

#### Timeouts

A call waits 15 seconds for its answer by default, then fails the script with what it
waited for. A resource that answers slowly by design (a long poll, a report) sets its own
wait in the configuration, as `30s`, `500ms`, `2m` or a number of milliseconds; one call
sets its own with `timeout(...)`, which wins:

```yaml
resources:
  metrics: { baseUrl: "https://metrics.example.com/api", timeout: 45s }
```

#### Bytes: files that are not text

`file(path)` reads a file as text; an image, a PDF or an archive goes with `bytes(path)`,
exactly as it is on disk. An answer keeps the bytes it came with, whatever its content:

```bbrun
let logo = bytes("fixtures/logo.png")            // image/png, from the extension
assets.put("/files/logo.png", logo)
assets.get("/files/logo.png", headers({ "Accept": "image/png" }))
assert response.headers["content-type"] == "image/png"
assert response.size == logo.size                // bytes received
assert response.sha256 == logo.sha256            // the same bytes, by their SHA-256
assets.put("/files/copy.png", base64Bytes(response.bytes, "image/png"))   // sent on again
```

Bytes have `size`, `sha256` (hex), `base64` and `contentType`. `response.body` stays the
answer as text (or JSON), so a binary answer's body is not meant to be read. A mock
resource reads bytes as their base64 text.

### WebSockets

`resource.websocket(path)` opens a WebSocket on an HTTP resource: at its base URL with
`ws://` for `http://` and `wss://` for `https://` (or at a whole address), with the
resource's credentials and the call's `headers({...})`, like any call. Its answer is
`101` and its value the open socket. A server that refuses answers as HTTP does
(`401`, `403`, `426`...): `response.status` and `response.body` are that answer, and the
value is its body. So check `response.status` before using the socket.

```bbrun
let ws = queues.websocket("/queues/orders/subscribe?max=5")
assert response.status == 101
let m = ws.receive(5000)                         // the next message, or null after 5 s
assert m.type == "message"
ws.send({"type": "ack", "id": m.id})             // an object goes as JSON, a string as it is
assert ws.receive(1000) == null : "nothing more"
ws.close()
assert ws.open == false
```

| Of a socket | |
| --- | --- |
| `ws.receive(ms)` | the next message the server sent, waiting at most `ms` (or `"5s"`; 5 s when left out): JSON as an object, other text as it is, a binary message as base64; `null` when none came in time or the socket is closed |
| `ws.send(value)` | sends a text message: a string as it is, anything else as JSON |
| `ws.close()` | closes it normally (1000) |
| `ws.open` | `true` until either side closed it |
| `ws.closeCode`, `ws.closeReason` | how it was closed (`1008`, `"No queue orders/x"`), `null` while open |

Subprotocols are offered with `headers({"Sec-WebSocket-Protocol": "q10, bearer.<token>"})`.
Messages wait in order until `receive` takes them; pings are answered by themselves. A
socket the script leaves open is closed when it ends. Every `receive`, `send` and
`close` is a `CALL` line of the log; only the opening counts as a request.

### `print`

```bbrun
print "sandbox ready in " + latency + "ms"
```

### Functions

```bbrun
function orderFor(customer, lines) {
    let total = 0
    for line in lines {
        total = total + line.price * line.qty
    }
    shop.post("/orders", {"customer": customer, "lines": lines, "total": total})
    assert response.status == 201 : "order for ${customer}: ${response.status}"
    return response.body
}

let order = orderFor("cus_1", [{"sku": "a1", "price": 5, "qty": 2}])
assert order.total == 10
```

- `function name(a, b) { ... }` declares a function; `return value` ends it with its
  value (without a `return`, its value is `null`). A script's functions are known from its
  first line, and so are those of a file it `include`s, from the include on: a library of
  steps is a file of functions.
- Its parameters and the variables it declares are its own: they do not change the
  script's variables of the same name, and are gone when it returns. It reads the
  script's variables, and the objects it is given are the caller's: setting a field of one
  changes it for the caller too.
- Calls inside it set the script's `response`, as calls anywhere do; `step`, `cleanup`
  and `assert` work inside it as outside.
- It is called with as many arguments as it has parameters, or the script fails. A
  function may call itself, up to 200 calls deep.
- A resource is passed like any other value, and its calls go to that resource:

  ```bbrun
  function askForAccount(pages, email) {
      pages.post("/sign-up", form({"email": email}))
      return response.status
  }
  assert askForAccount(keybePages, "rider@example.com") == 303
  ```
- A function of the script wins over a built-in function of the same name.

### Conditionals

```bbrun
if response.status == 200 {
    print "ok: " + response.body.id
} else if response.status == 201 {
    print "created"
} else {
    warn false : "unexpected status"
}
```

Conditions use truthiness. Blocks are `{ ... }` and contain any statements.

### Loops

```bbrun
for i in 1..10 {                    // range, INCLUSIVE of 10
    print "attempt " + i
}

for c in customers {                // for-each over a list/collection
    print c.name
}
```

- `for i in start..end` yields each integer from `start` to `end` inclusive.
- `for x in coll` iterates a list's elements (or an object's values).
- The loop variable is bound per iteration and remains in scope afterwards.
- `break` exits the innermost loop immediately:

```bbrun
for payment in payments {
    if payment.status == "canceled" {
        break
    }
}
```

There is no `continue`; there is no `while` — use `for` ranges.

### `return`

Ends the flow. Inside a **mock handler script** it produces the response — the
simple form of `respond(200, expr)`:

```bbrun
let entry = ledger[params.id]
if entry == null {
    respond(404, { "error": "payment not found" })   // custom status: use respond
} else {
    return entry                                      // status 200, body = entry
}
```

At the **top level** of a script it ends the flow and yields the value to the
caller. A flow without `return` has no result payload; execution is still
synchronous. In an embedded service, the host supplies request/context data:

```bbrun
let customer = customersApi.get("/customers/${request.path.id}")
let payments = paymentsApi.get("/payments?customer=${customer.id}")
return { "customer": customer, "payments": payments }
```

The returned value is exactly that value — no response envelope. A Java host
mapping it to HTTP applies its own convention: a non-null value means 200,
`null` means 204, and a script failure is the host's 5xx. Scripts only override
those defaults when business logic demands it:

- `status(404)` sets the HTTP status code for the host to send; it does not
  change the returned value's shape.
- `header("Location", "/orders/" + id)` adds a response header for the host.

```bbrun
ordersApi.get("/records/${request.path.id}")
if response.status == 404 {
    status(404)
    return { "code": "ORDER_NOT_FOUND" }
}
Order order = response.body
status(201)
header("Location", "/orders/" + order.id)
return order
```

Both arrive in the engine result as `ExecutionResult.statusCode()` and
`ExecutionResult.responseHeaders()`; without them a host falls back to its
default mapping. These are integration-flow signals for embedded hosts, not
mock-handler response controls.

A failed script leaves two messages in the result: `ExecutionResult.errorMessage()`
holds the diagnostics (step, line, expression, the value found, the last
response), for whoever runs the script; `ExecutionResult.reason()` holds only
the author's words (`assert body.weightKg > 0 : "weightKg must be positive"`
gives `weightKg must be positive`), for a host to show its own callers.

Prefer lookups as reads (`ledger[params.id]`) to accumulating a value and returning it.

### Embedded invocation inputs

`IntegrationEngine.execute(script, requestMap, contextMap)` binds `request`
and `context` for that invocation. Their shape is a host convention: for example,
`request.body`, `request.path.id`, `context.customerId`, and
`context.correlationId`. The host should supply caller identity separately from
the client body. These inputs are distinct from `response`, which always
describes the last resource call. Each invocation uses a fresh execution context.

See [the Java host and operation scripts](../examples/integration/order-service/README.md).
The separate [API test suite](../examples/testing/order-api/README.md) runs as a
client through the CLI and checks the public wire contract.

### `abort`

Throws an error and ends the execution prematurely. The reason is optional and,
when given, is any expression:

```bbrun
abort                                          // "Aborted at line N"
abort "payment not found"                      // "Aborted at line N: payment not found"
abort "failed for " + params.id                // reasons can be computed
```

## Response

Every resource dispatch updates the implicit `response` variable:

| Field     | Meaning |
| --------- | ------- |
| `response.status` | HTTP status code (or `201`/`200` for mocks) |
| `response.body`   | decoded payload (object, array, string, number, or `null`) |
| `response.headers`| response headers as an object: each header's first value |
| `response.headerValues` | every value of each header, as lists: `response.headerValues["set-cookie"]` |
| `response.time`   | request duration in ms |
| `response.bytes`  | the body exactly as it came, in base64 |
| `response.size`   | the body's size in bytes |
| `response.sha256` | the SHA-256 of the body's bytes, in hex (compare with a file's: `bytes(path).sha256`) |

An answer that was not bytes on a wire (a mock's, a database's) has the bytes of its
body as text (or JSON).

A mock resource answers from optional configured `routes` (see
[Mocks](https://bbrun.org/docs/configuration.html#mocks)): `verb + path` — with `{param}` placeholders — mapped to a response
from `data`, `file`, `expr` or `script`:

- `data` / `file` are static (literal YAML or a JSON fixture).
- `expr` is a BBRun expression evaluated with `body`, `params`, `query`, `verb`,
  `path`, `headers` bound; its value is the response body.
- `script` is a `.bbrun` handler. It runs **without** the project's domain
  models (mocks simulate the other side of the wire): typed declarations and
  `validate` fail inside mock scripts. The script produces the response with
  `return <expr>` (status 200) or, when status/headers matter,
  `respond(status, body)`; `params` carries path captures and `body` the
  request payload.

Requests that match no route keep the generic lifecycle: `post` appends to a
per-path collection and `get` on that path returns the array. On the path of one
object (the collection's path, then the object's `id`), `get` reads it, `put`
replaces it (or adds it when it is new), `patch` changes the fields it gives and
`delete` removes it (204); the array follows each of them.
See `examples/reference/testing/_reference/tests/08-mock-configuration.bbrun`.

A mock does not have to emulate HTTP: `type: mock` + `mock: <kind>` in
`bbrun.yaml` makes it a mock of a non-HTTP resource kind (`sql`, `queue`,
`email`, `file`). Its routes match by `op` (the dispatched operation) plus the
same `when` conditions — no lifecycle fallback, unmatched operations fail —
and the bindings are `op`, `args`, `headers` and `body` (the last argument).
See `examples/reference/testing/_reference/tests/10-mocks-of-non-http.bbrun`.

## Mappings & resources

See [Models and mappings](https://bbrun.org/docs/models.html) for the full guide. In short:

- A resource is bound to a model by naming the mapping that translates its inbound
  shape into **our domain models** — models live in domains (e.g. the multi-model
  `Commerce` domain: `Customer`, `Product`, `Order`, `OrderItem`,
  `PaymentIntent`); `authority` on a model records its origin (e.g. `external` for
  gateway-fed instances). There is no mappings directory and no per-resource
  `mappings` map: a resource declares one `mapping: "<name>"`, naming an entry
  some model declares.
- A *mapping definition* is DRef's: DRef owns its vocabulary, parses it, and
  decides whether it is valid. Its keys are `name`, `provider`, `version`,
  `description` and `fields`; each field is a bare property name, a
  `{"from", "to"}` rename, a `{"from": [...], "to": ...}` fusion of whichever
  listed source fields are present, and/or a `transform` chain.
  Chains are executed by DRef's own mapper, so the whole catalog is available:
  `lowerCase`, `upperCase`, `trim`, `prefix`, `suffix`, `stripPrefix`,
  `stripSuffix`, `replace`, `substring`, `join`, `multiply`, `divide`, `abs`,
  `round`, `roundTo`, `toNumber`, `toString`, `toBoolean`, `formatDate`,
  `default`, `constant`, `custom`.
- A mapping is declared inside the model it imports onto, in that model's
  `mapsFrom`, so **the enclosing model is what it produces**. Declaring the mapping
  on the model is what keeps a mapping and the shape of its target from drifting
  apart: there is only one place either is written.
- A malformed mapping is rejected when the domain document is read, not when a
  response arrives: an unknown transform, a transform whose `param` has the wrong
  type, a field with no `from`, and a duplicate `from` are all reported by DRef at
  startup, and bbrun registers no half-built mapping in their place.
- Typed declarations, and `validate`/`matches` against a mapping resource's raw
  `response.body`, both map implicitly — no explicit `map` needed.
- The raw payload is always retained (`response.body.amount` stays in cents).

## Grammar summary

```antlr
script          : statement* EOF ;

statement       : functionDecl | typedDeclaration | variableDecl | assignStatement
                | verbRequestStatement | mapStatement
                | validateStatement | assertStatement | warnStatement
                | printStatement | ifStatement | forStatement | returnStatement
                | breakStatement | abortStatement
                | statusStatement | headerStatement
                | goalStatement | stepStatement | cleanupStatement | includeStatement
                | expressionStatement | ';' ;

name            : IDENTIFIER | 'status' | 'header' ;   // a variable, loop variable or parameter
statusStatement : 'status' '(' expression ')' ;
headerStatement : 'header' '(' expression ',' expression ')' ;

goalStatement   : 'goal' expression ;
stepStatement   : 'step' expression block ;
cleanupStatement: 'cleanup' block ;
includeStatement: 'include' STRING ;

typedDeclaration: IDENTIFIER name '=' expression
                | IDENTIFIER '[' ']' name '=' expression ;
variableDecl    : 'let' name '=' expression ;
assignStatement : name ('.' IDENTIFIER | '[' expression ']')* '=' expression ;
functionDecl    : 'function' IDENTIFIER '(' (name (',' name)*)? ')' block ;
assertStatement : 'assert' expression (':' expression)? ;
warnStatement   : 'warn' expression (':' expression)? ;
mapStatement    : 'map' expression 'using' STRING ('as' IDENTIFIER)? ;
validateStatement: 'validate' expression 'as' IDENTIFIER (':' STRING)? ;
ifStatement     : 'if' expression block ('else' 'if' expression block)* ('else' block)? ;
forStatement    : 'for' name 'in' expression '..' expression block   // range
                | 'for' name 'in' expression block ;                 // for-each
breakStatement  : 'break' ;
returnStatement : 'return' expression ;        // mock handlers: respond(200, expr); top level: flow value
abortStatement  : 'abort' expression? ;
block           : '{' statement* '}' ;

expression      : primary
                | expression '.' (IDENTIFIER | httpVerb | keyword) '(' argumentList? ')'  // method call (resource ops, builtins)
                | expression '.' (IDENTIFIER | keyword)            // member access
                | expression '[' expression ']' | IDENTIFIER '(' argumentList? ')'
                | expression ('*'|'/') expression | expression ('+'|'-') expression
                | expression ('=='|'!='|'<'|'>'|'<='|'>=') expression
                | expression 'matches' IDENTIFIER | expression 'contains' expression
                | expression 'not' 'contains' expression | 'not' expression
                | expression 'and' expression | expression 'or' expression ;  // short-circuit
```

Reserved words: `let`, `map`, `using`, `validate`, `as`, `assert`, `warn`,
`print`, `if`, `else`, `for`, `in`, `break`, `return`, `abort`, `true`, `false`,
`null`, `is`, `matches`, `contains`, `not`, `and`, `or`, `get`, `post`, `put`,
`patch`, `delete`, `to`, `goal`, `step`, `cleanup`, `include`, `function`. None of
them names a variable, a loop variable, a parameter or a function: `for get in list` fails
with `'get' is a reserved word`.

`status` and `header` are statements (`status(201)`, `header("Location", url)`) and
names everywhere else: `for status in [200, 201]`, `let header = "x-trace"`,
`function check(status)`. Only a function cannot be called `status` or `header`.

Operation names such as `query`, `execute`, `send`, `receive`, `peek`, `list`,
`outbox` are **not** reserved: expression `.` + keyword is only matched in
method/member position, and reserved words must simply be written normally in
that position (`jobsQueue.receive()`, `{ to: "x" }`). A member or method name
that collides with a keyword is still allowed (`email.to`, `send({ to: .. })`).
