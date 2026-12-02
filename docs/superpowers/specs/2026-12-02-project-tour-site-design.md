# Project tour site (GitHub Pages) - design

## Intent
A permanent static tour of ChargeFlow at https://wiznick79.github.io/ChargeFlow/, like the author's
EventLab, qip and hotel-booking sites. It is linked from a CV and wiznick.net, so a recruiter can see
what the project is at any time. The live demo is not running; the site says so and says it is
deployed on request.

## Goals / non-goals
- Goals: explain the basics (what, architecture, one session, engineering highlights, honest numbers,
  tech stack), show the three existing screenshots, link to the repo, ADRs and architecture map.
- Non-goals: a live demo, new screenshots, a framework or build toolchain, duplicating the docs.
- Anti-goal: claims the repo does not back (every number comes from docs/performance.md or docs/azure.md).

## Approaches
1. Publish `docs/` directly with Pages: mixes markdown docs with the site. Rejected.
2. A framework (Jekyll, Astro): a toolchain for one page. Rejected.
3. **Chosen:** plain HTML and CSS in `site/`, assembled by `site/build.sh` (adds the architecture map
   and screenshots from `docs/`, so nothing is duplicated in git) and deployed by a GitHub Actions
   workflow. Approved by the author.

## Calls made by the builder
- Dark/light style shared with the architecture map.
- ADR links in the copied map are rewritten to GitHub URLs at build time.
- No contact e-mail on the page; links to the repo and wiznick.net only.
