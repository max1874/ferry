# Setup notes

> English | [简体中文](setup-notes.zh-Hans.md)

Start with the [quick start](../README.md#quick-start). These notes cover finding the server's address and asking an agent to help with installation.

## Find your LAN address

On the server computer, look for the private IPv4 address of the network shared with your phone:

| System | Where to look |
| --- | --- |
| Linux | Run `hostname -I` and choose the address for that network. |
| macOS | For the usual Wi-Fi interface, run `ipconfig getifaddr en0`; otherwise check the active connection in System Settings → Network. |
| Windows | Run `ipconfig` and find the IPv4 address under the active Wi-Fi or Ethernet adapter. |

Use that address for `FERRY_HOST_IP` in `.env`, then rerun the same Compose `up` command used during installation. Open its LAN URL on the computer before sharing the QR code. For example, `192.168.1.20` gives `http://192.168.1.20:42817` with the default port.

If several networks are available, choose the one your phone can reach. See the [network and proxy guide](docker-deployment.md#listen-address-options) for more complex setups.

## Deploy with your agent

Give this prompt to an agent that can run commands on your server computer:

> Install the latest stable Ferry from https://github.com/max1874/ferry/releases/latest using its Compose bundle and matching published image. First check Docker, Compose v2, CPU architecture, the port and existing data. Ask before installing dependencies or choosing between private networks; back up before upgrading an existing deployment. Allow access only from a trusted LAN; do not expose it to the public Internet or disable the firewall. Verify the container, logs and HTTP response. Tell me the version, directory, access URL and backup command, then guide me through a real phone-to-computer transfer. Distinguish what you verified from steps I still need to perform on my phone.

For an existing installation, follow the [backup and rollback guide](user-guide.md#update-and-back-up) before changing versions.
