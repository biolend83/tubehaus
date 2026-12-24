# Contributing to TubeHaus

Thanks for helping out! This page is about how issues and pull requests move along. How to build, run and
check the code is in the README's [Contributing](README.md#contributing) section.

## How an issue moves

| It arrives as | The triage team checks | It goes to |
|---|---|---|
| Bug report (the form asks for the app and version) | Can it be reproduced? `confirmed` + `P0`–`P2`, or `needs-info` | An area reviewer, or `help wanted` for whoever claims it |
| Feature idea | `needs-decision`: the maintainer decides these in one batch each week | `accepted`: can be built. Otherwise a reply with the reason |
| Question or support | Not a bug | An answer with a link, or Discussions / Discord |
| Duplicate | Already known | A link to the original, which gets the +1 |
| Pull request | Scope, and a linked issue for features | The area reviewer, then the maintainer merges |

Labels for where a change belongs (`android`, `tv`, `desktop`, `ios`, `appletv`, `web`, `server`, `docker`,
`translation`) are added for you: from the platform you pick in the issue form, and from the files a pull
request touches.

Everything open is on the [triage board](https://github.com/users/biolend83/projects/1), one column per step.
New issues and pull requests are added to it by themselves.

### What the labels mean

- `needs-triage`: nobody has looked yet. The triage team answers within 48 hours
- `needs-info`: waiting for the reporter (logs, version, an example video)
- `confirmed`: reproduced
- `P0` broken for everyone, `P1` broken for some or a main feature, `P2` small or cosmetic
- `needs-decision`: a feature idea waiting for the weekly decision
- `accepted`: decided, a pull request is welcome
- `help wanted` / `good first issue`: free to claim

## Before you build a feature

Open an issue (or find one) first and wait for `accepted`. Pull requests for features nobody agreed on often
end up closed, which wastes your time. Bug fixes and translations can go straight to a pull request.

## Claiming an issue

Comment `/claim` on an issue and it is assigned to you, so nobody builds the same thing twice. `/unclaim`
gives it back. An issue whose assignee hasn't updated it for 14 days is unassigned again (with a comment, and
never closed), so it is free for someone else; just `/claim` it again if you are still on it.

## Closing issues

An issue is closed when it is fixed and the reporter confirms it, or when it is a duplicate, a question
answered elsewhere, or a feature that was decided against (with the reason). Nothing is closed automatically
for being old.

## Roles

- **Triage team** (2–3 people, a weekly rotation; they label, assign and close, not merge):
  answers every new issue and pull request within 48 hours, adds labels, asks for logs and versions, closes
  duplicates and routes each issue to the right person
- **Area reviewers** (web, server/docker, Android + TV, desktop, iOS/tvOS, translations): review pull requests in
  their area first; they are listed in [`.github/CODEOWNERS`](.github/CODEOWNERS), so GitHub asks them
  automatically
- **Maintainer**: decides the `needs-decision` batch each week, and is the only one who merges and releases

Roles come after some time of useful issues, reviews or pull requests, not just by asking. Want to join the
triage team or review an area? Say so in `#development` on
[Discord](https://discord.gg/GX88xUZMgm) or in an issue.

## Pull requests

- Send app changes to `android-app`, server and web changes to `main` (see the README)
- Link the issue (`Fixes #123`); for a feature, an `accepted` one
- Say how you tested it, and whether an AI tool helped (see the README)
- A pull request stays open for at least a day and is tried before it is merged, unless it is an urgent fix
- Changed a script under `web/`? Run `npm i --no-save esbuild@0.25.12 && node scripts/legacy-js.mjs`: it writes the copies older TV browsers get (`web/old/`), and the check fails without them

By contributing you agree that your work is released under the [AGPL-3.0](LICENSE), like the rest of the project.
