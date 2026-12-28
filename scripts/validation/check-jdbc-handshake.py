#!/usr/bin/env python3
"""Check JSSE's selected TLS group on the isolated backend's outbound JDBC sessions."""
import re
import sys


def check(log):
    # A client offer can advertise ML-KEM even when the server selects X25519.
    # Inspect only received ServerHello messages, never offers or inbound TLS.
    messages = re.split(r'(?m)^javax\.net\.ssl\|', log)
    selected = [match.group(1).lower() for msg in messages
                if 'Consuming ServerHello handshake message' in msg
                for match in re.finditer(r'"named group"\s*:\s*"?([a-zA-Z0-9_-]+)', msg)]
    if not selected or any(group != 'x25519mlkem768' for group in selected):
        raise SystemExit('Missing or non-hybrid JDBC ServerHello in the synthetic startup trace')


if __name__ == '__main__':
    check(sys.stdin.read())
