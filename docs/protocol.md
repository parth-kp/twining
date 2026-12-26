# Twining protocol, version 1

The Mac listens (default port 47811) and advertises `_twining._tcp`. The phone always connects.
TLS 1.3, both sides present a self-signed P-256 certificate, each side pins the SHA-256 of the other's DER certificate.

## Frame

`u32 big-endian header length` (max 65536), `JSON header`, then `size` raw bytes (absent means 0).
Body limits: 64 MiB for `clip`, 1 MiB for `chunk`, 0 for everything else.

## Pairing

QR: `twining://pair?v=1&h=<ip,ip>&p=<port>&f=<mac cert sha256 hex>&s=<secret, base64url, 16 bytes>&n=<mac name>`

The secret works once and expires after 2 minutes. While no code is showing, the Mac refuses unknown certificates during the TLS handshake.

## Opening a channel

Phone: `{"t":"hello","v":1,"ch":"clip"|"file","name":..., "secret":<pairing only>, "dir":"up"|"down" <file only>}`
Mac: `{"t":"welcome","name":...}` or `{"t":"denied"}` and closes.

## Clip channel, long lived, both directions

- `{"t":"clip","id","kind":"text"|"image","mime","name","size"}` + body, answered by `{"t":"ack","id"}` within 5 seconds, otherwise the link is considered dead
- `{"t":"pause","on":bool}`
- `{"t":"ping"}` / `{"t":"pong"}`
- `{"t":"files"}` from the Mac: files are waiting, open a `down` channel
- `{"t":"unpair"}`

## File channel, opened on demand, one direction

1. Sender `{"t":"offer","id","name","mime","total"}`
2. Receiver `{"t":"accept","id","offset"}`; a non-zero offset resumes a partial transfer with the same id
3. Sender `{"t":"chunk","id","size"}` + body, repeated
4. Sender `{"t":"end","id","sha256"}` covering the whole file
5. Receiver `{"t":"done","id","ok"}`

The sender repeats from 1 for the next file, or sends `{"t":"bye"}`. Either side may send `{"t":"cancel","id"}`; both then drop the file and close the channel.
