"""Makes the Ycash copy of the wallet library from the Zcash one in ../backend-lib.

The Rust code is the same. The copy is built with the Ycash network settings in `patches/`, sends
change to Sapling (Ycash has no newer shielded pool), and only exports the functions of the two
classes that the wallet uses, under names of their own. So both libraries can be loaded at once,
and the Zcash one stays exactly as it is.
"""
import pathlib
import re
import shutil

here = pathlib.Path(__file__).resolve().parent
backend = here.parent / "backend-lib"


def read(path):
    return path.read_text(encoding="utf-8")


def write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8", newline="\n")


def replace(text, old, new, count=1):
    if text.count(old) != count:
        raise SystemExit(f"Expected {count} of {old!r}, found {text.count(old)}")
    return text.replace(old, new)


JNI = "Java_cash_z_ecc_android_sdk_internal_jni_"
KEEP = ("RustBackend_", "RustDerivationTool_")


def exports(text):
    """Renames the exported functions that are used, and stops exporting the others."""

    def change(match):
        name = match.group(2)
        if name.startswith(tuple(JNI + k for k in KEEP)):
            return match.group(0).replace(JNI, JNI + "Ycash")
        return match.group(1).replace("pub ", "") + name

    text = re.sub(
        r'#\[unsafe\(no_mangle\)\]\n((?:#\[[^\n]*\]\n)*pub (?:unsafe )?extern "(?:C|system)" fn )(Java_\w+)',
        change,
        text,
    )
    return text


source = backend / "src/main/rust"
target = here / "src/main/rust"
shutil.rmtree(target, ignore_errors=True)
for path in sorted(source.rglob("*.rs")):
    text = exports(read(path))
    if path.name == "lib.rs":
        text = replace(text, "change_memo,\n            ShieldedPool::Orchard,", "change_memo,\n            ShieldedPool::Sapling,")
        text = replace(
            text,
            "scan_cached_blocks(\n            &network,\n            &db_cache,",
            "scan_cached_blocks(\n            &network,\n            &tree_sizes::WithTreeSizes {\n"
            "                blocks: &db_cache,\n                before: &from_state,\n            },",
        )
        text = replace(text, "mod tor;\n", "mod tor;\nmod tree_sizes;\n")
        start = text.index("fn parse_network(")
        end = text.index("\n}\n", start)
        text = (
            text[:start]
            + """fn parse_network(value: u32) -> anyhow::Result<Network> {
    match value {
        // The main network has the Ycash settings in this library
        2 => Ok(MainNetwork),
        _ => Err(anyhow!("Invalid network type: {}. Expected 2 for Ycash.", value)),
    }"""
            + text[end:]
        )
    write(target / path.relative_to(source), "#![allow(dead_code)]\n" + text if path.name == "lib.rs" else text)

shutil.copy(here / "tree_sizes.rs", target / "tree_sizes.rs")

left = [l for p in target.rglob("*.rs") for l in re.findall(r"no_mangle\)\]\n(?:#.*\n)*.*fn (Java_\w+)", read(p))]
if not left or any("_jni_Ycash" not in l for l in left):
    raise SystemExit("Unexpected exports")
print(len(left), "functions exported")

cargo = read(backend / "Cargo.toml")
cargo = replace(cargo, 'name = "zcash-android-wallet-sdk"', 'name = "ycash-android-wallet-sdk"')
cargo = replace(cargo, 'name = "zcashwalletsdk"', 'name = "ycashwalletsdk"')
cargo = replace(
    cargo,
    "[patch.crates-io]\n",
    '[patch.crates-io]\nzcash_protocol = { path = "patches/zcash_protocol" }\nzcash_address = { path = "patches/zcash_address" }\n',
)
write(here / "Cargo.toml", cargo)

# The same versions of everything, with the two patched packages taken from this folder
lock = read(backend / "Cargo.lock")
lock = replace(lock, 'name = "zcash-android-wallet-sdk"', 'name = "ycash-android-wallet-sdk"')
for name in ("zcash_protocol", "zcash_address"):
    lock, n = re.subn(rf'(name = "{name}"\nversion = "[^"]*"\n)source = .*\nchecksum = .*\n', r"\1", lock)
    if n != 1:
        raise SystemExit(f"{name} is not in Cargo.lock once")
packages = lock.split("[[package]]\n")
write(here / "Cargo.lock", "[[package]]\n".join(packages[:1] + sorted(packages[1:], key=lambda p: re.findall('"(.*?)"', p)[:2]) ))

kotlin = "src/main/java/cash/z/ecc/android/sdk/internal/jni"
for name in ("RustBackend", "RustDerivationTool"):
    text = read(backend / kotlin / f"{name}.kt")
    text = re.sub(r"\bRust(Backend|DerivationTool)\b", r"YcashRust\1", text)
    if name == "RustBackend":
        text = replace(text, '"zcashwalletsdk"', '"ycashwalletsdk"')
    package, rest = text.split("\n", 1)
    write(
        backend / "src/ycash/java/cash/z/ecc/android/sdk/internal/jni" / f"Ycash{name}.kt",
        f"// Made by ycash-lib/generate.py from {name}.kt\n{package}\n{rest}",
    )

# The Sapling tree after every 10,000th block, from a Ycash server's GetTreeState
assets = here.parent / "sdk-lib/src/main/assets/co.electriccoin.zcash/checkpoint/ycash"
shutil.rmtree(assets, ignore_errors=True)
shutil.copytree(here / "checkpoints", assets)
