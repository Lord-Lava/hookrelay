# Security policy

## Supported versions

Security fixes are made on `main` and released as a new tag. Only `main` and the latest release tag
are supported; older tags do not receive fixes. HookRelay is pre-production: there is no
long-term-support line yet.

## Reporting a vulnerability

Do not open a public issue or pull request for a vulnerability.

Report it privately through GitHub Security Advisories: open the repository's **Security** tab and
choose **Report a vulnerability**. Include the affected version or commit, the steps to reproduce,
and the impact you expect. Do not include real customer data or live credentials.

Operator note: the form exists only when "Private vulnerability reporting" is enabled in the
repository settings (Settings, Code security). That is a setting the maintainer must switch on; it
cannot be changed from the repository contents. Until it is on, contact the maintainer
(`@Lord-Lava`) through GitHub and ask for a private channel before sharing details.

## What to expect

| Step | Target |
|---|---|
| Acknowledgement | within 3 business days |
| Triage and severity assessment | within 7 days |
| Fix or mitigation, Critical | within 7 days of triage |
| Fix or mitigation, High | within 30 days of triage |
| Fix or mitigation, Medium and Low | within 90 days of triage or the next scheduled release |

These are targets, not guarantees. Coordinated disclosure: please wait for the fix, or 90 days after
your report, before publishing details; we will agree a date with you.

## Scope

In scope: the HookRelay backend and API (`backend/`), authentication and tenant isolation, webhook
delivery including SSRF controls, signing, the deployment files in `deploy/`, and the build and
release pipeline in `.github/`.

Out of scope: findings that need an already compromised host or administrator account, missing
hardening headers without a demonstrated impact, denial of service by volume alone, vulnerabilities
in third-party software that HookRelay does not use in a vulnerable way (report those upstream), and
social engineering.

## Safe harbour

We will not pursue legal action against, or ask law enforcement to investigate, people who make a
good-faith effort to follow this policy: they test only against their own deployments or accounts,
avoid privacy violations and service degradation, do not access or keep other tenants' data beyond
what is needed to show the issue, and report promptly.

## Credit

With your consent we credit reporters in the advisory and release notes. Tell us how you want to be
named, or that you prefer to stay anonymous.
