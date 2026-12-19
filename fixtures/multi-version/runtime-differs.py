#!/usr/bin/env python3
"""runtime-differs.py: exit 0 only if two multi-version fixture jars bundle different runtime code (#312).

    runtime-differs.py JAR_A VARIANT_A LINE_A JAR_B VARIANT_B LINE_B

Each jar bundles its runtime relocated into takxr/multi_version_<variant>/runtime/. The class lists are compared, and
each class present in both is compared byte for byte after the relocated package name is normalised (the names have
the same length, so the class files stay comparable). Classes holding their jar's takx-reactive version string (the
build info) are left out: they differ whenever the versions do, whatever the code. Prints what differs; exit 1 when
nothing does, 2 on bad input.
"""
import sys
import zipfile


def runtime(jar, variant, line):
    prefix = f"takxr/multi_version_{variant}/runtime/"
    own = f"multi_version_{variant}".encode()
    classes, stamped = {}, set()
    with zipfile.ZipFile(jar) as z:
        for name in z.namelist():
            if not (name.startswith(prefix) and name.endswith(".class")):
                continue
            data = z.read(name)
            rel = name[len(prefix):]
            if line.encode() in data:
                stamped.add(rel)
            classes[rel] = data.replace(own, b"multi_version_X")
    return classes, stamped


def main(argv):
    if len(argv) != 7:
        print(__doc__.strip().splitlines()[2].strip(), file=sys.stderr)
        return 2
    a, a_stamped = runtime(argv[1], argv[2], argv[3])
    b, b_stamped = runtime(argv[4], argv[5], argv[6])
    if not a or not b:
        print(f"runtime-differs: no relocated runtime classes in {argv[1] if not a else argv[4]}", file=sys.stderr)
        return 2
    only_a = sorted(set(a) - set(b))
    only_b = sorted(set(b) - set(a))
    skip = a_stamped | b_stamped
    changed = sorted(k for k in set(a) & set(b) if k not in skip and a[k] != b[k])
    if not (only_a or only_b or changed):
        print(f"runtime-differs: the two runtimes are the same code ({len(a)} classes; "
              f"{len(skip)} version-stamped classes left out)", file=sys.stderr)
        return 1
    show = lambda xs: ", ".join(xs[:4]) + (" ..." if len(xs) > 4 else "")
    print(f"runtime-differs: different code: {len(only_a)} class(es) only in {argv[2].upper()} ({show(only_a)}), "
          f"{len(only_b)} only in {argv[5].upper()} ({show(only_b)}), {len(changed)} changed ({show(changed)}); "
          f"{len(skip)} version-stamped class(es) left out")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
