# 120 — Production database on a dedicated node

## Source

Owner direction (2026-12-31): production databases move off the Swarm manager to dedicated
database servers, so that application load and database load cannot affect each other. The
manager keeps the label `role=db`; the database servers carry `role=db-prod`.

## Scope

**In:** the production Stack takes the role label of the database node from
`BUILDHOUND_DB_ROLE`, default `db`; the node preflight accepts more than one node with that
label; policy tests and operator documentation.

**Out:** staging, which stays on `role=db`; moving the data, which the owner's infrastructure
repository does; replication or failover between database servers.

## Design

- `stack.yaml`: `db` and `backup` use `node.labels.role == ${BUILDHOUND_DB_ROLE:-db}` and keep
  `node.id == ${BUILDHOUND_DB_NODE_ID}`. The default keeps the current placement, so this
  change can merge and deploy before the data moves.
- `staging-stack.yaml` keeps the literal `role == db`.
- `verify-db-node.sh`: the configured node must carry the label and be Ready and Active. It no
  longer requires that exactly one node has the label, because there are two database servers.
  The node ID selects the server.
- `validate-stack.sh` checks both services against the expected role.
- Both scripts accept only `db` and `db-prod`, so the database credentials cannot land on an
  application or review node.

At the move, the operator sets `BUILDHOUND_DB_ROLE=db-prod` and the new `BUILDHOUND_DB_NODE_ID`
in the protected Dokploy environment. `deploy-release` preserves that environment.

## Test strategy

- Policy tests: the production Stack uses the variable with its default, staging the literal.
- Preflight tests: one of two labelled nodes is accepted; a missing, unlabelled, Down or drained
  node is rejected; the role is configurable.
- Render and validate the production Stack with the default and with `db-prod`.

## Risks

- A manifest without this change, deployed after the move, asks for `role == db` on a node that
  has `role=db-prod`. No node matches: the database stays down instead of starting with old data
  on the old node. The fix is to deploy a release that contains this change.
- The old node keeps its volume as a fallback. Setting the variables back would start that old
  data; the README forbids it. The operator removes the old volume two weeks after the move.
- Volumes are local. When the database server is lost, restore from the encrypted backups, as
  before.
- No new secrets. The database password and the backup credentials reach the new node as Swarm
  secrets, only for the services that use them.

## Exit criteria

- The policy suite and both renders pass.
- After the move, the production database and backup run on the database server, the dashboard
  serves the same data, and a new encrypted backup completes.
