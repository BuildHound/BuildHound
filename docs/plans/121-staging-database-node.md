# 121 — Staging database on a dedicated node

## Source

Owner direction (2026-12-31): the staging database moves off the Swarm manager to
`dokploy-db-2`, the database server for staging. Production stays on `dokploy-db-1` (plan 120).

## Scope

**In:** the staging Stack takes the role label of the database node from `BUILDHOUND_DB_ROLE`,
default `db`, as production does since plan 120; policy tests and operator documentation.

**Out:** moving the data, which the owner's infrastructure repository does with its own approval;
review environments, which keep `role=review`.

## Design

- `staging-stack.yaml`: `db` and `backup` use `node.labels.role == ${BUILDHOUND_DB_ROLE:-db}` and
  keep `node.id == ${BUILDHOUND_DB_NODE_ID}`. The default keeps the current placement, so this
  change can merge and deploy before the data moves.
- `validate-stack.sh`: the exception for staging goes. Both environments accept only `db` and
  `db-prod`.
- Both database servers carry `role=db-prod`, so the label does not keep staging off the
  production server. The node ID selects the server, and the README says which one.

At the move, the operator sets `BUILDHOUND_DB_ROLE=db-prod` and the new `BUILDHOUND_DB_NODE_ID`
in the environment of the staging Compose.

## Test strategy

- Policy tests: both Stacks use the variable with its default.
- CI renders and validates the staging Stack with the default and with `db-prod`.
- `validate-stack.sh` rejects the literal `role == db` when `db-prod` is configured, and rejects
  the role of an application node.

## Risks

- As in plan 120: a manifest from before this change finds no node after the move, so the staging
  database stays down instead of starting with old data. The fix is to deploy a release that
  contains this change.
- The old node keeps its volume as a fallback. Setting the variables back would start that old data.
- No new secrets. The staging credentials reach the new node in the service environment, under the
  exception of plan 087.

## Exit criteria

- The policy suite and all renders pass.
- After the move, the staging database and backup run on `dokploy-db-2`, the dashboard serves the
  same data, and a new encrypted backup completes.
