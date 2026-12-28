#!/usr/bin/env python3
"""Fail if an inspected JVM is older than the Java4Shell-fixed Temurin 25 build."""
import re
import sys


def check(output):
    match = re.search(r'(?:openjdk|java) version "(\d+(?:\.\d+)*)"', output)
    build = re.search(r'Temurin-(\d+(?:\.\d+)*)\+(\d+)\b', output)
    if not match or not build or match[1] != build[1]:
        raise ValueError('Expected an Eclipse Temurin version report.')
    version = tuple(int(part) for part in match[1].split('.'))
    minimum = (25, 0, 5, 1)
    if version[0] != 25 or version < minimum or (version == minimum and int(build[2]) < 2):
        raise ValueError('Temurin 25.0.5.1+2 or a newer Java 25 security patch is required.')
    return f'{match[1]}+{build[2]}'


if __name__ == '__main__':
    try:
        print('Verified patched Temurin ' + check(sys.stdin.read()))
    except ValueError as error:
        sys.exit(str(error))
