# Twining protocol, version 2

Computers listen (default port 47811) and advertise `_twining._tcp`. The device that did the pairing always connects: the phone that scanned, or the computer that picked the other from its list. It is the **dialer**, the other the **listener**. A device can have any number of both.

A phone listens only while its code is on screen or while it is paired with a phone that scanned it. It advertises `_twining-phone._tcp` instead, with the same `id`, because computers offer to pair with every `_twining._tcp` they see and can't pair with a phone that way. It answers `ch:"pair"` and version 1 with `denied`, without using up the secret.
TLS 1.3, both sides present a self-signed P-256 certificate, each side pins the SHA-256 of the other's DER certificate.

## Frame

`u32 big-endian header length` (max 65536), `JSON header`, then `size` raw bytes (absent means 0).
Body limits: 64 MiB for `clip`, 1 MiB for `chunk`, 0 for everything else.

## Pairing

The advertised service has a TXT entry `id`: the first 16 hex digits of the computer's certificate fingerprint. A computer withdraws the service when it quits. Others can remember one that crashed for over an hour, so a list of computers shows only those that accept a TCP connection, which is closed again before TLS.

QR: `twining://pair?v=1&h=<ip,ip>&p=<port>&f=<listener cert sha256 hex>&s=<secret, base64url, 16 bytes>&n=<listener name>`

The secret works once and expires after 2 minutes. While no code is showing, the listener refuses unknown certificates during the TLS handshake.

## Opening a channel

Dialer: `{"t":"hello","v":2,"icon":...,"ch":"clip"|"file","name":..., "secret":<pairing only>, "dir":"up"|"down" <file only>}`
Listener: `{"t":"welcome","v":2,"name":...,"icon":...}` or `{"t":"denied"}` and closes.

## Clip channel, long lived, both directions

- `{"t":"clip","id","kind":"text"|"image","mime","name","size","age"}` + body, answered by `{"t":"ack","id"}` within 5 seconds, otherwise the link is considered dead
- `{"t":"pause","on":bool}`
- `{"t":"ping"}` / `{"t":"pong"}`
- `{"t":"me","name","icon"}`: this device was renamed
- `{"t":"files"}` from the listener: files are waiting, open a `down` channel
- `{"t":"unpair"}`

## File channel, opened on demand, one direction

1. Sender `{"t":"offer","id","name","mime","total"}`
2. Receiver `{"t":"accept","id","offset"}`; a non-zero offset resumes a partial transfer with the same id
3. Sender `{"t":"chunk","id","size"}` + body, repeated
4. Sender `{"t":"end","id","sha256"}` covering the whole file
5. Receiver `{"t":"done","id","ok"}`

The sender repeats from 1 for the next file, or sends `{"t":"bye"}`. Either side may send `{"t":"cancel","id"}`; both then drop the file and close the channel.

## Passing copies on

- `id` stays the same on every hop. `age` is the milliseconds since it was copied, so clocks need not agree. The sender works it out as it starts writing, the receiver subtracts it from the time it read the **header**, both on a clock that runs during sleep. Clamp to 0 to 86400000. Missing means 0, except from a version 1 computer in the first 3 seconds of a clip channel: that may be an old copy catching up, so take it as 600000.
- Each device knows its newest copy: id, time, and for 10 minutes the content. Every change of its own clipboard becomes the newest, including secrets, files and anything copied while paused, but those have no content and are never sent.
- On `clip`: always `ack` first. Then ignore it if the id was seen before (remember the last 256), if we are paused, or if its time is more than 1 second before our newest. Otherwise it is the newest: use it and pass it on.
- One rule sends everything. Per link, remember the last id it sent us or acknowledged. While our newest has content and a different id, and neither side is paused, send it. Run this when the newest changes, a link connects, an `ack` arrives or a pause ends. A slow device therefore skips to the latest.
- Pausing drops our own content, so nothing copied here before or during our pause is sent after it. A device that resumes still gets the newest copy the others made.
- A `clip` that isn't acknowledged closes only that device's link.

## Pause between versions

`pause` says whether the sender itself is paused. On a new clip channel both sides send it first, and neither sends a copy until it has the other's. Files are not started towards a paused device.

A version 1 device has one shared pause for both sides and no `v` in its welcome (`v` is 1 in its hello):
- a version 1 phone never sends `pause` first, so don't wait for it
- keep its pause with its entry on disk. Send it `on` when either we or it are paused; if it resumes while we are paused, send `on` again
- to a version 1 computer, send `pause` on connecting only when we are paused; when we pause or resume, take its state to be the same as ours

## Pairing two computers

The listener must have its pairing screen open, which is what lets an unknown certificate through the handshake. The dialer accepts any certificate for this one connection.

1. Dialer `{"t":"hello","v":2,"ch":"pair","name","icon"}`
2. Listener picks 32 random bytes `B`, sends `{"t":"commit","name","icon","sha256":hex(SHA-256(B))}`
3. Dialer picks 32 random bytes `A`, sends `{"t":"nonce","nonce":hex(A)}`
4. Listener `{"t":"nonce","nonce":hex(B)}`; the dialer checks it against the hash and drops the connection if it differs
5. Both show six digits: the first 8 bytes of `SHA-256("twining-pair" || listener fingerprint, raw 32 bytes || dialer fingerprint, raw 32 bytes || A || B)` as a big-endian number modulo 1000000, zero-padded
6. When its person agrees, the dialer sends `{"t":"match"}`
7. When its own person has agreed and `match` has arrived, the listener stores the dialer, then sends `{"t":"paired"}`
8. On `paired` the dialer stores the listener and connects normally

Closing the connection, or 2 minutes, means no. However an attempt ends, the listener stops accepting new ones until its screen shows a new code. Test vector: listener fingerprint 32 bytes of `11`, dialer 32 bytes of `22`, `A` 32 bytes of `33`, `B` 32 bytes of `44` gives `650758`.

One attempt at a time; others get `{"t":"denied"}`. If two computers pick each other, the one with the lower fingerprint stays the dialer: it denies the other's attempt, and the other drops its own and accepts. Pairing again with a known device replaces its entry, including which side connects.

Names are at most 63 bytes of UTF-8, cut at a character. Half-received files are kept per sender, in `partial/<first 16 hex digits of the fingerprint>/`.
