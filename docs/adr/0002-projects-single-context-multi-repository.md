# 2. Projects: one work order, several repositories, one context

Date: 2026-12-23 — Status: accepted

## Context

A functional ticket often touches several repositories (front, back, a shared lib, infrastructure). The previous
factory (`sw-factory-back`) first ran one child work order per repository, exchanging plans, then moved to one work
order with every repository in the same sandbox (its ADR 0002): children could not see each other's code, so the
cross-repository contract was reconciled by reading prose.

## Decision

- A **project** is a named, ordered set of repositories, each tagged (`lib`, `back`, `front`, `transverse`...), with
  its own settings layer (`project:<key>`, between the global layer and the work order). Tables `projects` and
  `project_repositories`.
- A work order may target a project. Its classifier answers a `scope` (repository keys or tags); the `resolve-scope`
  action records the selected repositories (`work_order_repositories`), the first one becoming the work order's own.
  Nothing selected: a `scope` gate lets a person choose (`POST /api/work-orders/{id}/scope`).
- Runs see every repository: `input.repositories[]` (key, directory, tags, commands). The worker clones each in
  `/workspace/<directory>` (git directories apart, read-only), runs one sandbox over all of them, and keeps a bundle
  per repository (`run_bundles.repository`). Tests run per repository; the evidence holds the totals and each
  repository's results. A push pushes every repository with commits of its own.
- One draft PR per pushed repository, each naming the others; ready, review requests and merges apply to all.
  Merges go in tag order (`lib` → `back` → `front` → `transverse`, then the project's order); a failure names what is
  merged already. PR events are keyed by repository and number; a merge (or passed checks) on one PR steers nothing
  until all are.
- A work order on one repository is unchanged: no row in `work_order_repositories` is needed, its PR stays in the
  facts (`pr.number`).

## Consequences

- Context and cost grow with the scope; the classifier's scope is the lever.
- One red repository blocks the work order; incremental merges can leave a lib change merged whose consumer is not
  (named in the failure, never reverted).
- Two shapes remain (one repository in the facts, several in rows): every multi-repository path is behind
  `scope().size() > 1`.
