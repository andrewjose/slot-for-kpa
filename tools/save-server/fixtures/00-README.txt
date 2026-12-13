Fixture format (shared by test_save_server.py and WG1's Kotlin tests).
Files *.http replay in name order against ONE fresh server, so state carries over. Credentials: test / secret.
Each file: request line, headers, blank line, optional body, then a line '### EXPECT' and checks:
  status: <code>                 exact status
  header: <Name>                 header present
  header: <Name> = <value>       header equals value (case-insensitive name)
  body: <text>                   body equals text exactly
  body-contains: <text>          body contains text
The body ends at the line '### EXPECT' (the newline before it is not part of the body). Lines use LF.
Content-Length is stated explicitly when there is a body. The Host header is 127.0.0.1 (replace with the fake's host).
Paths are already percent-encoded exactly as WebDavClient must send them.
Layout notes: the version copy of a save goes to slot-saves/_versions/<Core>/<stem>/<yyyyMMdd-HHmmss>-<device>.<ext> (fixtures 15a, 16, 17, 17a, 18);
COPY onto an existing file is 412 for Overwrite F and T (17, 17a); MOVE is 405 (22a, the client has no MOVE call).
