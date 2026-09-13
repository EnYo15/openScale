#!/usr/bin/env python3
"""
Reproduces the R-MSC01 impedance field-mapping analysis from the raw
btsnoop capture, so it can be independently checked rather than taken
on faith.

Input: btsnoop_hci_95kg_102_5kg_103_7kg_session.log
  A real HCI snoop capture (Android "Bluetooth HCI snoop log" ->
  adb bugreport) of the official Renpho "Morpho Scan" app connecting
  to a R-MSC01 scale (MAC B4:56:5D:5E:29:3A) and taking 3 weigh-ins.

What this does:
  1. Parses the btsnoop file (pure Python, no external deps).
  2. Finds every LE connection to the scale's MAC address (there are
     3 separate connect/disconnect cycles in this capture, one per
     weigh-in - see the printed connection list).
  3. For the FIRST of those connections, extracts and reassembles the
     3-fragment INDICATE payload on the FFB3 characteristic (ATT
     handle 0x0022) into the 48-byte final result.
  4. Prints the raw 8x uint16 big-endian impedance values (bytes 16-31
     of that 48-byte result) for direct comparison against the CSV
     export's "Bioelectrical impedance" columns for the SAME weigh-in
     (95.00 kg, timestamped 12:40 Sep.12,2026 in MorphoScanData_export.csv).

Run: python3 verify_impedance_mapping.py btsnoop_hci_95kg_102_5kg_103_7kg_session.log
"""
import struct
import sys


def parse_btsnoop_records(path):
    with open(path, "rb") as f:
        data = f.read()
    assert data[:8] == b"btsnoop\x00", "not a btsnoop file"
    offset = 16
    records = []
    idx = 0
    while offset < len(data):
        if offset + 24 > len(data):
            break
        orig_len, incl_len, flags, drops, ts = struct.unpack(">IIIIq", data[offset:offset + 24])
        offset += 24
        pkt = data[offset:offset + incl_len]
        offset += incl_len
        records.append((idx, ts, flags, pkt))
        idx += 1
    return records


def fmt_bdaddr(b):
    return ":".join(f"{x:02X}" for x in reversed(b))


def find_scale_connections(records, scale_mac="B4:56:5D:5E:29:3A"):
    """Returns list of (connect_idx, conn_handle, disconnect_idx)."""
    open_handles = {}
    connections = []
    for idx, ts, flags, pkt in records:
        if not pkt or pkt[0] != 0x04:
            continue
        body = pkt[1:]
        if len(body) < 2:
            continue
        evt_code, plen = body[0], body[1]
        params = body[2:2 + plen]
        if evt_code == 0x3E and len(params) >= 1 and params[0] in (0x01, 0x0A) and len(params) >= 12:
            handle = struct.unpack("<H", params[2:4])[0]
            addr = fmt_bdaddr(params[6:12])
            if addr == scale_mac:
                open_handles[handle] = idx
        elif evt_code == 0x05 and len(params) >= 4:
            _, handle, _ = struct.unpack("<BHB", params[0:4])
            if handle in open_handles:
                connections.append((open_handles.pop(handle), handle, idx))
    return connections


def get_att_events(records, start_idx, end_idx, conn_handle):
    events = []
    for idx, ts, flags, pkt in records:
        if idx < start_idx or idx > end_idx:
            continue
        if not pkt or pkt[0] != 0x02:
            continue
        body = pkt[1:]
        if len(body) < 4:
            continue
        handle_flags, data_len = struct.unpack("<HH", body[0:4])
        if (handle_flags & 0x0FFF) != conn_handle:
            continue
        l2cap = body[4:4 + data_len]
        if len(l2cap) < 4:
            continue
        l2len, cid = struct.unpack("<HH", l2cap[0:4])
        l2payload = l2cap[4:4 + l2len]
        if cid != 4 or not l2payload:
            continue
        events.append((idx, l2payload[0], l2payload))
    return events


def reassemble_first_result(events, indicate_handle=0x0022):
    """Collects fragments for the first msgId seen on the INDICATE handle
    and returns the reassembled 48-byte payload."""
    fragments = {}
    for idx, opcode, pl in events:
        if opcode != 0x1D or len(pl) < 3:
            continue
        att_handle = struct.unpack("<H", pl[1:3])[0]
        if att_handle != indicate_handle:
            continue
        val = pl[3:]
        if len(val) < 20:
            continue
        msg_id = val[0] | (val[1] << 8)
        frag_idx = val[3]
        payload16 = val[4:20]
        fragments.setdefault(msg_id, {})[frag_idx] = payload16
        if len(fragments[msg_id]) == 3 and all(i in fragments[msg_id] for i in (0, 1, 2)):
            full = fragments[msg_id][0] + fragments[msg_id][1] + fragments[msg_id][2]
            return msg_id, full
    return None, None


def main():
    if len(sys.argv) < 2:
        print(f"Usage: {sys.argv[0]} <btsnoop_hci.log>")
        sys.exit(1)

    records = parse_btsnoop_records(sys.argv[1])
    print(f"Parsed {len(records)} HCI records.\n")

    conns = find_scale_connections(records)
    print(f"Found {len(conns)} connection(s) to the R-MSC01:")
    for i, (c_idx, handle, d_idx) in enumerate(conns):
        print(f"  [{i}] connect@{c_idx} handle=0x{handle:04x} disconnect@{d_idx}")
    print()

    if not conns:
        print("No scale connections found - is this the right capture file?")
        sys.exit(1)

    # This capture contains 4 separate connections (this file was pulled
    # after several weigh-ins across two different app sessions - see the
    # printed list above). Print the reassembled result for EVERY
    # connection so each can be matched to its corresponding CSV row by
    # weight, instead of assuming the first one is the one you want.
    for i, (connect_idx, conn_handle, disconnect_idx) in enumerate(conns):
        events = get_att_events(records, connect_idx, disconnect_idx, conn_handle)
        msg_id, full = reassemble_first_result(events)

        print(f"--- Connection [{i}] (handle 0x{conn_handle:04x}) ---")
        if full is None:
            print("  Could not reassemble a full 3-fragment result here.\n")
            continue

        raw_weight = ((full[7] & 0xFF) << 8) | (full[8] & 0xFF)
        weight_kg = (raw_weight + 65536 + 10) / 1000.0
        print(f"  msgId={msg_id}  hex={full.hex()}")
        print(f"  Weight (bytes 7-8, BE, +65536+10): {weight_kg:.3f} kg")

        impedance_block = full[16:32]
        impedance = [
            ((impedance_block[j * 2] & 0xFF) << 8) | (impedance_block[j * 2 + 1] & 0xFF)
            for j in range(8)
        ]
        print("  8x raw impedance values (BE uint16, 0.1 ohm units):")
        for j, v in enumerate(impedance):
            print(f"    index {j}: {v}  ({v / 10.0:.1f} ohm)")
        print()

    print(
        "Match each connection above to the CSV row with the SAME weight,\n"
        "then compare its 8 impedance values against that row's five\n"
        "'Bioelectrical impedance' R/Xc column pairs in\n"
        "MorphoScanData_export.csv (Right Arm, Left Arm, Trunk, Right Leg,\n"
        "Left Leg - each stored as value*10, e.g. CSV '207.1' == raw 2071)."
    )


if __name__ == "__main__":
    main()
