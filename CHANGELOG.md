# Changes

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
  the first field, then the numbers read of the JSON answer).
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
