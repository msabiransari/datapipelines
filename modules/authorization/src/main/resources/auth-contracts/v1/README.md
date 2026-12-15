# Authorization contract v1

The JSON files in this directory describe offline contracts. Datapipelines does not load them into the running application.

- `catalog.schema.json` accepts a System-only or Business projection with `schema_version` and `writer_contract_version` both set to integer `1`. `standalone.json` and `business.json` are synthetic registrations.
- `fixtures.schema.json` describes the decisions, decoded claims, event, admissions, settlements, transitions, and error envelopes in `cases.json`. Writer contract version `1` identifies the settlement interface independently of Flyway.
- `baseline.schema.json` describes `system-baseline.json`, the current System inventory at the source revision in that file. The role cells preserve the exact vocabulary from `docs/auth.md` §7.6. The expected registrations come from the reviewed tables in §§7.6, 8.3 and 8.6 and the base sources. The integration checks observe live handlers, filters, streams, jobs, key kinds and tools separately. Template controls and internal callers are source evidence.

An operation pins its action, policy, resource and channel set. The authority scope describes the caller. A `resource_workspace_id`, when supplied, binds the resource independently. Internal edges require an exact `parent_id` and `parent_version`. Reserved registrations preserve their original wire templates. The validator compares uppercase methods and normalized templates for collisions, including aliases. Business starts with zero agent tools. The tool case adds its channel to one isolated fixture.

System pipeline cache inspection and eviction require separate permissions held by workspace administrators in their workspace and by super administrators. Business role inspection and eviction require separate permissions held by designated Business administrators. Self-permissions use the current authenticated context. Only the authorizer can call the private role reader.

## Validate an offline projection

With JDK 21, prepare the classpath once from the checkout. Gradle verifies the locked dependencies during preparation.

```bash
dp-test gradle :modules:authorization:prepareAuthValidator
CP=$(cat modules/authorization/build/auth-validator.classpath)
CATALOG="$PWD/modules/authorization/src/main/resources/auth-contracts/v1/business.json"
java -cp "$CP" co.datapipelines.authorization.CatalogValidator --catalog "$CATALOG"
```

For a consumer projection, replace `CATALOG` with its absolute JSON path. The prepared classpath is absolute and machine-local. The Java command can run from a different directory without a server, database, network or Gradle daemon.

- Acceptance exits `0` and prints `OK schema_version=1 writer_contract_version=1 operations=N` to stdout. `standalone.json` has 12 operations and `business.json` has 48.
- Invalid content exits `1` with empty stdout and `INVALID <json-pointer> <code>` on stderr. The root pointer is `/`. Diagnostics use lexical pointer and code order. `invalid/` supplies the refusal cases.
- Bad arguments or an unreadable file exit `2` with empty stdout and `USAGE --catalog <file>` on stderr.

`dp-test gradle :modules:authorization:clean :modules:authorization:check` checks the catalog and the CLI functions in-process. The inventory has its own integration check through `AuthSurfaceInventoryE2eTest` alongside the existing role and entry walks.
