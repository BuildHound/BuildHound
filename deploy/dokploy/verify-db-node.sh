#!/bin/sh
# The database node must carry the role label and be Ready and Active. Other nodes may have the
# same label: BUILDHOUND_DB_NODE_ID selects the one that holds the volume.
set -eu
: "${BUILDHOUND_DB_NODE_ID:?must be the Swarm ID of the database node}"
role=${BUILDHOUND_DB_ROLE:-db}

nodes=$(docker node ls \
  --filter "node.label=role=$role" \
  --format '{{.ID}}|{{.Status}}|{{.Availability}}')
state=$(printf '%s\n' "$nodes" | awk -F '|' -v id="$BUILDHOUND_DB_NODE_ID" '$1 == id { print $2 "/" $3 }')

if [ -z "$state" ]; then
  printf 'configured BUILDHOUND_DB_NODE_ID %s is not a Swarm node labelled role=%s\n' \
    "$BUILDHOUND_DB_NODE_ID" "$role" >&2
  exit 1
fi
if [ "$state" != Ready/Active ]; then
  printf 'database node %s is %s, expected Ready/Active\n' "$BUILDHOUND_DB_NODE_ID" "$state" >&2
  exit 1
fi
printf 'database placement validated: role=%s on %s\n' "$role" "$BUILDHOUND_DB_NODE_ID"
