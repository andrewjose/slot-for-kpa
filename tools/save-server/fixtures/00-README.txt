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
ROM library (WP-1, 10-server.md): fixtures 40-45a use /slot-roms. 40 creates the roms root, which exists on a real server (there MKCOL answers 405);
it is here only because the fixture server starts on an empty data folder. 42 create-only PUT without If-None-Match: * -> 428; 43 with it -> 201 and a
"sha256-..." ETag (files up to 64 MiB); 44 the same path again -> 412; 45 .slotignore is not writable (403); 45a DELETE -> 405.
Range (WP-2, 10-server.md 5): 46 Range bytes=0-2 -> 206 "ROM" with Content-Range bytes 0-2/7 and Accept-Ranges: bytes; 47 suffix bytes=-3 -> 206 "ONE";
48 bytes=7- on a 7-byte file -> 416 with Content-Range: bytes */7.
Resumable PUT (WP-3, 10-server.md 6): 49 HEAD with Slot-Upload-Id -> Slot-Upload-Offset 0; 50 first chunk bytes 0-3/8 -> 202 offset 4; 51 chunk at a wrong
offset (2-5/8) -> 409 with the held offset 4, nothing written; 52 last chunk 4-7/8 -> 201 with the sha256 ETag of "ABCDEFGH" (atomic rename).
Request queue + page (WP-6, 10-server.md 8 and 10): 53 POST a get request to _requests/odin3.json -> 201 with an ETag and {"id": "r-..."}; 54 unknown op -> 400;
55 PUT of the queue without If-Match -> 428; 56 GET /roms/ -> 200 HTML with the Content-Security-Policy header.
