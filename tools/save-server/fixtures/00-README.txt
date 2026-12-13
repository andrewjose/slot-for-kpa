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
