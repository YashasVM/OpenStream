# Stream over a hotspot

The phone and the computer can use a hotspot instead of a Wi-Fi router. Internet access and mobile data are not needed.

| Setup | What to do |
| --- | --- |
| The computer shares its hotspot | Join it from the phone. |
| The phone shares its hotspot | Join it from the computer. |
| Another phone shares its hotspot | Join it from both the streaming phone and the computer. |

Open OBS and the OpenStream app. They find each other within a few seconds, and the connection is labelled **Hotspot**.

4K and HDR still need a USB cable.

## If they do not find each other

1. On Windows, allow OBS through the firewall for **public** networks. Windows treats most hotspots as public.
2. In the app, open **Settings**, then **Computer address**, and type the computer's IPv4 address. A Windows hotspot normally uses `192.168.137.1`.
3. Or, in OBS, open the OpenStream source properties and fill in **Phone address (if not found)**. The address is in the app under **Settings**, then **Phone check**.

One address on either side is enough.

Some hotspots stop connected devices from reaching each other. This is called client or AP isolation. OpenStream cannot work around it. Turn the option off, or let the phone or the computer share the hotspot itself.

OpenStream uses UDP 51615 for discovery, UDP 9100 for video and TCP 9101 for camera controls.

Anyone on the same network can open the phone's camera stream, so set a password on the hotspot.
