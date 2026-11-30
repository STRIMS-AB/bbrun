# Earlier feature demonstrations

These are preserved language/handler experiments from before the two runnable
use-case examples. Some exercise generic in-memory mock behavior rather than a
real API contract; some combine assertions and mapping demonstrations. They are
not the recommended templates for API coverage or request-driven service logic.

Start instead with:

- [Testing one backend as an app client](../testing/order-api/README.md)
- [Implementing that backend's operations](../integration/order-service/README.md)

The earlier files retain their relative domain/config paths within this folder.
The old OAuth2 script is illustrative and requires appropriate resource config,
mappings and credentials before it can be run against a real provider.

Newer language and protocol features each have one here, in `testing/_reference/tests/`:
`11-functions-and-objects.bbrun` (functions, setting fields, merging objects, `${...}` in
any string; runs on the mocks), `_12-bytes-timeouts-and-addresses.bbrun` (files as bytes,
`timeout(...)`, whole addresses as paths) and `_13-websockets.bbrun`. The last two need real
services: point `assetsApi` and `eventsApi` in that folder's `bbrun.yaml` at yours. Their
names start with `_`, so a run of the folder leaves them out; name one to run it.
