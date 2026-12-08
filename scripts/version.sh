#!/bin/sh
# The version rule of the app (docs/ru/RELEASES.md, docs/en/RELEASES.md):
# MAJOR.MINOR.PATCH, each a single digit 0-9. The next release adds one to
# the last number and carries at 9; 1.9.9 is followed by 2.0.0.
#
#   scripts/version.sh next [<version>]   print the next version
#   scripts/version.sh check [<tag>]      verify build.gradle, the notes and
#                                         (given a tag) that the tag matches
#
# `check` is what CI and the release workflow run: it refuses two-digit parts
# such as 1.12.0, a missing release-notes file, or a tag that is not
# v<versionName>.
set -eu
cd "$(dirname "$0")/.."
gradle=android/app/build.gradle

say() { printf '%s\n' "$*" >&2; }

version_name() {
    sed -n 's/^ *versionName "\(.*\)"$/\1/p' "$gradle" | head -n 1
}

version_code() {
    sed -n 's/^ *versionCode \([0-9][0-9]*\)$/\1/p' "$gradle" | head -n 1
}

valid() {
    echo "$1" | grep -Eq '^[0-9]\.[0-9]\.[0-9]$'
}

split() {
    major=${1%%.*}
    rest=${1#*.}
    minor=${rest%%.*}
    patch=${rest#*.}
}

# The next version by the rule: add one to the last, carry at nine.
next_of() {
    split "$1"
    patch=$((patch + 1))
    if [ "$patch" -gt 9 ]; then
        patch=0
        minor=$((minor + 1))
        if [ "$minor" -gt 9 ]; then
            minor=0
            major=$((major + 1))
        fi
    fi
    printf '%s.%s.%s\n' "$major" "$minor" "$patch"
}

# The newest release tag, if the checkout has any.
newest_tag() {
    exclude=${1:-}
    if [ -n "$exclude" ]; then
        git describe --tags --abbrev=0 --match 'v[0-9]*' --exclude "$exclude" 2>/dev/null || true
    else
        git describe --tags --abbrev=0 --match 'v[0-9]*' 2>/dev/null || true
    fi
}

cmd_next() {
    current=${1:-$(version_name)}
    if [ -z "$current" ]; then
        say "version.sh: no versionName in $gradle"
        exit 1
    fi
    if ! valid "$current"; then
        # A release made before the rule (1.12.0): the first legal successor
        # is the start of the next line.
        say "version.sh: $current has a part above nine; the next version is 2.0.0"
        printf '2.0.0\n'
        return
    fi
    next_of "$current"
}

cmd_check() {
    tag=${1:-}
    name=$(version_name)
    code=$(version_code)
    if [ -z "$name" ]; then
        say "version.sh: no versionName in $gradle"
        exit 1
    fi
    if ! valid "$name"; then
        # The release made before the rule (1.12.0) stays where it is: a part
        # above nine is allowed only while the version is that very release,
        # that is, nobody bumped it yet. The next one must be legal.
        last=$(newest_tag)
        if [ -n "$last" ] && [ "$name" = "${last#v}" ]; then
            say "version.sh: $name is the last release made before the rule; the next version is $(cmd_next "$name")"
        else
            say "version.sh: versionName $name is not MAJOR.MINOR.PATCH with single digits 0-9 (the next legal version is $(cmd_next))"
            exit 1
        fi
    fi
    if [ -z "$code" ] || [ "$code" -lt 1 ]; then
        say "version.sh: versionCode must be a positive integer"
        exit 1
    fi
    notes=".github/release-notes/v$name.md"
    if [ ! -f "$notes" ]; then
        say "version.sh: $notes is missing: every release has its notes (the release body comes from it)"
        exit 1
    fi
    if [ -n "$tag" ] && [ "$tag" != "v$name" ]; then
        say "version.sh: tag $tag does not match versionName $name (the tag must be v<versionName>)"
        exit 1
    fi
    # A release may not go backwards: the newest other tag must be older.
    previous=$(newest_tag "${tag:-}")
    if [ -n "$previous" ]; then
        prev=${previous#v}
        if valid "$prev"; then
            split "$prev"
            pmajor=$major; pminor=$minor; ppatch=$patch
            split "$name"
            if [ "$major" -lt "$pmajor" ] ||
               { [ "$major" -eq "$pmajor" ] && [ "$minor" -lt "$pminor" ]; } ||
               { [ "$major" -eq "$pmajor" ] && [ "$minor" -eq "$pminor" ] && [ "$patch" -le "$ppatch" ]; }; then
                say "version.sh: versionName $name is not newer than the newest tag $previous"
                exit 1
            fi
        fi
    fi
    printf 'version %s (versionCode %s) with %s\n' "$name" "$code" "$notes"
}

case "${1:-}" in
    next) shift; cmd_next "$@" ;;
    check) shift; cmd_check "$@" ;;
    *) say "usage: scripts/version.sh next [<version>] | check [<tag>]"; exit 2 ;;
esac
