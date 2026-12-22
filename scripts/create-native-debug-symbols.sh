#!/usr/bin/env sh
set -eu

script_dir=$(cd "$(dirname "$0")" && pwd)
repo_root=$(cd "$script_dir/.." && pwd)
cd "$repo_root"

variant="mainnetRelease"
build_number=$(
    awk -F= '
        /^[[:space:]]*versionCode[[:space:]]*=/ {
            value = $2
            gsub(/[[:space:]]/, "", value)
            print value
            exit
        }
    ' app/build.gradle.kts
)
case "$build_number" in
    ''|*[!0-9]*)
        echo "Unable to read numeric versionCode from app/build.gradle.kts." >&2
        exit 1
        ;;
esac

output="app/build/outputs/native-debug-symbols/$variant/native-debug-symbols-$build_number.zip"
output_dir=$(dirname "$output")
dependency_symbols_dir="app/build/intermediates/native-debug-symbol-artifacts"
shipped_dir="app/build/outputs/bitkit/$variant"
# The Paykit library is left out while Paykit 0.2.0-rc1 publishes no native-debug-symbols archive; add it back
# with the first Paykit release that publishes one.
required_libs="libbitkitcore.so libldk_node.so libvss_rust_client_ffi.so"
archive_symbol_suffixes=".dbg .sym"

tmp_dirs=""
cleanup() {
    for dir in $tmp_dirs; do
        rm -rf "$dir"
    done
}
trap cleanup EXIT

# Sets new_tmp_dir instead of printing it: a $(...) caller would run in a subshell and never
# register the directory for cleanup.
make_tmp_dir() {
    new_tmp_dir=$(mktemp -d)
    tmp_dirs="$tmp_dirs $new_tmp_dir"
}

local_properties_value() {
    key="$1"
    if [ ! -f "$repo_root/local.properties" ]; then
        return
    fi

    awk -F= -v key="$key" '$1 == key { value = $0; sub(/^[^=]*=/, "", value) } END { print value }' \
        "$repo_root/local.properties" | sed 's/\\ / /g'
}

find_readelf() {
    local_ndk_dir=$(local_properties_value "ndk.dir")
    local_sdk_dir=$(local_properties_value "sdk.dir")

    for ndk_dir in \
        "${ANDROID_NDK_ROOT:-}" \
        "${ANDROID_NDK_HOME:-}" \
        "${NDK_HOME:-}" \
        "$local_ndk_dir" \
        "${ANDROID_HOME:+$ANDROID_HOME/ndk}" \
        "${ANDROID_SDK_ROOT:+$ANDROID_SDK_ROOT/ndk}" \
        "${local_sdk_dir:+$local_sdk_dir/ndk}"; do
        if [ -z "$ndk_dir" ]; then
            continue
        fi

        for candidate in \
            "$ndk_dir"/toolchains/llvm/prebuilt/*/bin/llvm-readelf \
            "$ndk_dir"/*/toolchains/llvm/prebuilt/*/bin/llvm-readelf; do
            if [ -x "$candidate" ]; then
                echo "$candidate"
                return
            fi
        done
    done

    if command -v llvm-readelf >/dev/null 2>&1; then
        command -v llvm-readelf
        return
    fi

    if command -v readelf >/dev/null 2>&1; then
        command -v readelf
        return
    fi

    echo "llvm-readelf or readelf is required to validate native debug symbols." >&2
    exit 1
}

readelf_bin=$(find_readelf)

has_dwarf_debug_metadata() {
    "$readelf_bin" -S "$1" | grep -Eq '\.debug_info'
}

validate_symbol_tree() {
    root="$1"

    for abi in arm64-v8a armeabi-v7a; do
        for lib_name in $required_libs; do
            lib="$root/$abi/$lib_name"
            if [ ! -f "$lib" ]; then
                echo "Missing required native symbol library '$abi/$lib_name'." >&2
                exit 1
            fi

            if ! has_dwarf_debug_metadata "$lib"; then
                echo "Native debug symbols unavailable: '$abi/$lib_name' has no .debug_info DWARF metadata." >&2
                echo "Refusing to create '$output' from stripped native libraries." >&2
                echo "Publish or consume native dependencies with full DWARF debug metadata before releasing." >&2
                exit 1
            fi
        done
    done
}

build_id() {
    "$readelf_bin" -n "$1" | awk '/Build ID:/ { print $3; exit }'
}

# Symbols only symbolicate the exact binary they were built with, so every shipped native library
# must carry the same Build ID as its symbol file.
validate_symbols_match_shipped_libs() {
    root="$1"
    make_tmp_dir
    shipped_root=$new_tmp_dir
    checked=0

    for artifact in "$shipped_dir"/*.aab "$shipped_dir"/*.apk; do
        if [ ! -f "$artifact" ]; then
            continue
        fi

        artifact_dir="$shipped_root/$(basename "$artifact")"
        mkdir -p "$artifact_dir"
        # unzip exits 11 when a pattern matches nothing, which is expected for one of the two layouts.
        unzip_status=0
        unzip -q "$artifact" 'lib/*/*.so' 'base/lib/*/*.so' -d "$artifact_dir" 2>/dev/null || unzip_status=$?
        if [ "$unzip_status" -ne 0 ] && [ "$unzip_status" -ne 11 ]; then
            echo "Failed to read native libraries from '$artifact' (unzip exit '$unzip_status')." >&2
            exit 1
        fi

        for abi in arm64-v8a armeabi-v7a; do
            for lib_name in $required_libs; do
                for shipped in "$artifact_dir/lib/$abi/$lib_name" "$artifact_dir/base/lib/$abi/$lib_name"; do
                    if [ ! -f "$shipped" ]; then
                        continue
                    fi

                    shipped_id=$(build_id "$shipped")
                    symbols_id=$(build_id "$root/$abi/$lib_name")
                    if [ -z "$shipped_id" ] || [ "$shipped_id" != "$symbols_id" ]; then
                        echo "Native debug symbols do not match '$artifact' for '$abi/$lib_name'." >&2
                        echo "Shipped Build ID '${shipped_id:-none}', symbols Build ID '${symbols_id:-none}'." >&2
                        echo "Build without -PuseMavenLocal so dependencies and their symbols come from the same published release." >&2
                        exit 1
                    fi
                    checked=$((checked + 1))
                done
            done
        done
    done

    if [ "$checked" -eq 0 ]; then
        echo "No '$variant' APK or AAB with native libraries found in '$shipped_dir'." >&2
        echo "Run './gradlew :app:bundleMainnetRelease', then './gradlew :app:assembleMainnetRelease' as a separate run, before creating release symbols." >&2
        exit 1
    fi
}

extract_archive_lib() {
    archive="$1"
    tmp_dir="$2"
    abi="$3"
    lib_name="$4"

    entry="$abi/$lib_name"
    if unzip -q "$archive" "$entry" -d "$tmp_dir" 2>/dev/null; then
        return
    fi

    for suffix in $archive_symbol_suffixes; do
        entry="$abi/$lib_name$suffix"
        if unzip -q "$archive" "$entry" -d "$tmp_dir" 2>/dev/null; then
            mv "$tmp_dir/$entry" "$tmp_dir/$abi/$lib_name"
            return
        fi
    done

    echo "Native debug symbols archive is missing '$abi/$lib_name' or accepted AGP variants '$abi/$lib_name.dbg' / '$abi/$lib_name.sym'." >&2
    exit 1
}

copy_archive_symbols() {
    archive="$1"
    tmp_dir="$2"

    for abi in arm64-v8a armeabi-v7a; do
        mkdir -p "$tmp_dir/$abi"
        for lib_name in $required_libs; do
            copied=false
            entry="$abi/$lib_name"
            if copy_archive_entry "$archive" "$tmp_dir" "$abi" "$lib_name" "$entry"; then
                copied=true
            fi

            if [ "$copied" = false ]; then
                for suffix in $archive_symbol_suffixes; do
                    entry="$abi/$lib_name$suffix"
                    if copy_archive_entry "$archive" "$tmp_dir" "$abi" "$lib_name" "$entry"; then
                        copied=true
                        break
                    fi
                done
            fi
        done
    done
}

copy_archive_entry() {
    archive="$1"
    tmp_dir="$2"
    abi="$3"
    lib_name="$4"
    entry="$5"
    output_lib="$tmp_dir/$abi/$lib_name"

    if ! unzip -Z -1 "$archive" "$entry" >/dev/null 2>&1; then
        return 1
    fi

    if [ -f "$output_lib" ]; then
        echo "Duplicate native debug symbol entry '$abi/$lib_name' found while reading '$archive'." >&2
        echo "Refusing to overwrite symbol metadata from an earlier archive." >&2
        exit 1
    fi

    unzip -q "$archive" "$entry" -d "$tmp_dir"
    if [ "$entry" != "$abi/$lib_name" ]; then
        mv "$tmp_dir/$entry" "$output_lib"
    fi
}

validate_output_zip() {
    archive="$1"
    zip -T "$archive" >/dev/null

    make_tmp_dir
    tmp_dir=$new_tmp_dir
    for abi in arm64-v8a armeabi-v7a; do
        for lib_name in $required_libs; do
            extract_archive_lib "$archive" "$tmp_dir" "$abi" "$lib_name"
        done
    done

    validate_symbol_tree "$tmp_dir"
    validate_symbols_match_shipped_libs "$tmp_dir"
}

create_output_zip_from_tree() {
    root="$1"

    validate_symbol_tree "$root"
    validate_symbols_match_shipped_libs "$root"

    mkdir -p "$output_dir"
    rm -f "$output_dir"/native-debug-symbols*.zip

    (
        cd "$root"
        zip -qr "$repo_root/$output" arm64-v8a armeabi-v7a
    )

    zip -T "$output" >/dev/null
    echo "Native debug symbols: $output"
    ls -lh "$output"
}

if [ -d "$dependency_symbols_dir" ]; then
    make_tmp_dir
    tmp_dir=$new_tmp_dir
    found_archive=false

    for archive in "$dependency_symbols_dir"/*.zip; do
        if [ ! -f "$archive" ]; then
            continue
        fi

        found_archive=true
        copy_archive_symbols "$archive" "$tmp_dir"
    done

    if [ "$found_archive" = false ]; then
        echo "No native debug symbol archives found in '$dependency_symbols_dir'." >&2
        echo "Run './gradlew :app:syncNativeDebugSymbolArtifacts' before creating release symbols." >&2
        exit 1
    fi

    create_output_zip_from_tree "$tmp_dir"
    exit 0
fi

if [ -f "$output" ]; then
    validate_output_zip "$output"
    echo "Native debug symbols: $output"
    ls -lh "$output"
    exit 0
fi

native_lib_dir=""
for candidate in "app/build/intermediates/merged_native_libs/$variant"/*/out/lib; do
    if [ -d "$candidate" ]; then
        native_lib_dir="$candidate"
        break
    fi
done

if [ -z "$native_lib_dir" ]; then
    echo "No merged native libraries found for '$variant'." >&2
    exit 1
fi

make_tmp_dir
tmp_dir=$new_tmp_dir

for abi in arm64-v8a armeabi-v7a; do
    source_dir="$native_lib_dir/$abi"
    if [ ! -d "$source_dir" ]; then
        echo "Missing native libraries for '$abi' in '$native_lib_dir'." >&2
        exit 1
    fi

    mkdir -p "$tmp_dir/$abi"
    found_lib=false
    for lib in "$source_dir"/*.so; do
        if [ -f "$lib" ]; then
            cp "$lib" "$tmp_dir/$abi/"
            found_lib=true
        fi
    done

    if [ "$found_lib" = false ]; then
        echo "No native libraries found for '$abi' in '$source_dir'." >&2
        exit 1
    fi
done

create_output_zip_from_tree "$tmp_dir"
