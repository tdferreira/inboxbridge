"""Build a temporary inventory for versions:display-dependency-updates.

The application imports a large BOM. Report the artifacts actually resolved
by dependency:list, including indirect and test dependencies, without
proposing changes to the platform's dependency management.
"""
import sys
import xml.etree.ElementTree as ET


def inventory(lines):
    project = ET.Element("project")
    for key, value in (("modelVersion", "4.0.0"), ("groupId", "dev.inboxbridge"),
                       ("artifactId", "inventory"), ("version", "1")):
        ET.SubElement(project, key).text = value
    dependencies = ET.SubElement(project, "dependencies")
    for line in lines:
        if not line.strip() or line.strip() == "The following files have been resolved:":
            continue
        parts = line.split()[0].split(":")
        if len(parts) not in (5, 6):
            raise ValueError("Unexpected dependency:list format")
        group, artifact, kind, *classifier, version, scope = parts
        dep = ET.SubElement(dependencies, "dependency")
        for key, value in (("groupId", group), ("artifactId", artifact),
                           ("type", kind), ("version", version), ("scope", scope)):
            ET.SubElement(dep, key).text = value
        if classifier:
            ET.SubElement(dep, "classifier").text = classifier[0]
    if not len(dependencies):
        raise ValueError("No dependencies resolved")
    print(f"Checking {len(dependencies)} resolved Maven dependencies", file=sys.stderr)
    return ET.tostring(project, encoding="unicode")


if __name__ == "__main__":
    print(inventory(sys.stdin))
