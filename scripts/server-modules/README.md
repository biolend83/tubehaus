# How the server became modules

Until December 2026 the server was 40-odd files in `server/parts`, all run in one shared namespace. These scripts turned
them into `server/tubehaus`, real Python modules that import what they use (462d1856). They have done their job and
nothing here runs any more; they are kept for whoever wants to see how it was done.

They only work on a checkout that still has `server/parts`, the last one being 5b1a8e14. With Python 3.14:

    git worktree add ../before 5b1a8e14
    sh scripts/server-modules/redo.sh ../before

- `layout.py`: which file goes where
- `split.py`: the move itself, working out the imports; `entry.py`: the start file; `rest.py`: tests, CI and docs
- `handler_split.py`: the request handler, by subject
- `check.py`: stops if a definition, statement or comment got lost on the way
- `partest.py <checkout>`: the server's tests, in four groups at once
- `live.py`, `live_acc.py <old checkout> <new checkout>`: the old and the new server side by side, with the same
  requests (run them in this folder; `live.py` asks YouTube)
