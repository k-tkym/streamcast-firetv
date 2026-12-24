# Security Policy

## Reporting a Vulnerability

Please report security issues privately via GitHub's
[private vulnerability reporting](https://github.com/k-tkym/streamcast-firetv/security/advisories/new)
instead of opening a public issue.

## Scope notes

- The Fire TV app runs an unauthenticated HTTP server on the local network
  (port 8765) by design; it is intended for trusted home LANs only.
  Reports that restate this documented behavior are not treated as
  vulnerabilities, but ideas to reduce the risk are welcome.
- The Chrome extension only sends data to the Fire TV address the user
  configured, and only on explicit user action.
