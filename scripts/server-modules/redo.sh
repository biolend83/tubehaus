#!/bin/sh
# the whole move again on a checkout that still has server/parts: redo.sh <checkout>   (Python 3.14: PYTHON=...)
set -e
[ -d "$1/server/parts" ] || { echo "$1 has no server/parts: see README.md"; exit 1; }
repo=$(cd "$1" && (pwd -W 2>/dev/null || pwd))
cd "$(dirname "$0")"
py=${PYTHON:-python3.14}
old=$(mktemp -d); trap 'rm -rf "$old"' EXIT
cp "$repo"/server/parts/*.py "$old"/
"$py" split.py "$repo" && "$py" entry.py "$repo" && "$py" check.py "$old" "$repo"
"$py" rest.py "$repo"
"$py" handler_split.py "$repo"     # after rest.py: web/handler.py by subject
