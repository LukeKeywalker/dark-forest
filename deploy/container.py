"""Allow readers published through this container's own Docker bridge gateway."""

import os
from pathlib import Path
import socket
import struct

if "DARKFOREST_READ_CLIENTS" not in os.environ:
    for line in Path("/proc/net/route").read_text().splitlines()[1:]:
        fields = line.split()
        if fields[1] == "00000000" and int(fields[3], 16) & 2:
            os.environ["DARKFOREST_READ_CLIENTS"] = socket.inet_ntoa(struct.pack("<I", int(fields[2], 16)))
            break

from darkforest.web.__main__ import main

main()
