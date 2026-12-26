# Many devices: design (1.3)

Asked for: pair any number of phones, tablets, Macs and PCs, computer to computer included. A copy goes everywhere. Files go only to the devices chosen, several at once if wanted. Devices can be named and given an icon.

## Must hold

- Updating from 1.2 keeps the existing pairing. A 1.3 device keeps working with a 1.2 one.
- A copy never bounces, never arrives twice, and an older copy never replaces a newer one.
- A file never goes to a device nobody chose.
- One device being away never slows, blocks or drains the others.
- Two computers can't be paired by someone in the middle without the numbers differing.

## Not in 1.3

Phone paired straight to phone (copies still pass between them through a shared computer), folders, files passed on through another device.

## Behaviour

| | |
|---|---|
| Copy | Sent to every connected device, and each passes it on. Devices that come back within 10 minutes catch up, unless something newer arrived |
| Files, one device connected | Sent there |
| Files, several connected | A list with ticks. The last choice is ticked already. Nothing is sent until Send is pressed |
| Files, none connected | Computer: queued if only one device is paired, otherwise the list, with devices marked as away. Phone: says it can't find a device, as before |
| Files copied on a computer | As above, so with several connected they wait in the panel instead of sending themselves |
| Pause | Only this device: it neither sends, receives nor passes on. Others show it as paused. Kept across restarts. A paused device can't be ticked for files |
| Unpair | One device at a time, on both sides |
| Names and icons | Each device has its own name and icon, shown on the others. A paired device can also be given a different name and icon here only |

Icons: `laptop desktop phone tablet home work game music heart star leaf bolt`. Unknown or missing: `phone` for a device that connects to us, `laptop` for one we connect to.

## Pairing two computers

Either computer opens **Add a device**. The other does the same and picks it from the nearby list, or types its address. Both show the same six digits and **They match** is pressed on both.

A typed code was rejected: anyone in the middle could try all million offline. Here each side commits before it sees the other's random number, so a middleman gets one guess in a million per attempt, in plain sight.

## Approaches

| | Trade-off | |
|---|---|---|
| Every device passes copies on, by id | Works whatever is paired with whatever; needs an id and an age on each copy | **Picked** |
| One computer is the hub | Simpler, but nothing works while it sleeps | |
| Everything pairs with everything | No passing on, but five devices need ten pairings | |
