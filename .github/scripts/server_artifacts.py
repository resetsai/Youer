"""Download explicitly versioned server test artifacts and require their pinned SHA-256."""
import hashlib
import time
import urllib.parse
import urllib.request

AGENT = "Youer-Integration/1.0 (https://github.com/resetsai/Youer)"


def fetch(url):
    if urllib.parse.urlsplit(url).scheme != "https":
        raise ValueError(url)
    for attempt in range(3):
        try:
            request = urllib.request.Request(url, headers={"User-Agent": AGENT})
            with urllib.request.urlopen(request, timeout=90) as response:
                return response.read()
        except OSError:
            if attempt == 2:
                raise
            time.sleep(2 ** attempt)


def download(url, path, digest):
    data = fetch(url)
    if hashlib.sha256(data).hexdigest() != digest.lower():
        raise ValueError(f"SHA-256 mismatch for {url}")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    print(f"Verified {url} sha256={digest}", flush=True)


def install_releases(root):
    download("https://cdn.modrinth.com/data/1u6JkXh5/versions/ecqqLKUO/worldedit-bukkit-7.3.8.jar",
             root / "plugins/WorldEdit.jar",
             "b11e40546987c1c9c5f8af216bba89a265a5ffac8dccd92273f61ebb86040556")
    download("https://cdn.modrinth.com/data/uXXizFIs/versions/x7kQWVju/ferritecore-7.0.3-neoforge.jar",
             root / "mods/ferritecore.jar",
             "d87ea28262715ebff45b8a82d493e6b468e7a4521bc021df5d88302196d030a8")
    download("https://github.com/Multiverse/Multiverse-Core/releases/download/5.9.0/multiverse-core-5.9.0.jar",
             root / "plugins/Multiverse-Core.jar",
             "5eef63454113aa9a0fe1b2e7a624c24b6020b0cbd16f9b2575b102a8f719de1c")
    download("https://github.com/embeddedt/ModernFix/releases/download/5.26.1%2B1.21.1/"
             "modernfix-neoforge-5.26.1%2Bmc1.21.1.jar",
             root / "mods/modernfix.jar",
             "4b0b0f36813255592d5b0d1eebd8fd2219e27038cc8966dd53b2209dd69bb058")
    download("https://github.com/CaffeineMC/lithium/releases/download/mc1.21.1-0.15.4/"
             "lithium-neoforge-0.15.4%2Bmc1.21.1.jar",
             root / "mods/lithium.jar",
             "488f33216030c1cb0baa33e59de3d657d08d5795a6c2080c8c8bbbc133fc8757")
    download("https://cdn.modrinth.com/data/fALzjamp/versions/P3y2MXnd/Chunky-Bukkit-1.4.40.jar",
             root / "plugins/Chunky.jar",
             "2a5477fc80f71012e15ade1ce34dbeb836e17623b28db112492c0f1443c09721")


def install_biomes(root):
    base = "https://cdn.modrinth.com/data/"
    for path, digest in (
        ("kkmrDlKT/versions/6e8GCrLb/TerraBlender-neoforge-1.21.1-4.1.0.8.jar",
         "0c49b5ef447a7f09100e9a210888a7347fbda0aa75322063991f6063b25fe3f9"),
        ("s3dmwKy5/versions/S2TfWrZR/GlitchCore-neoforge-1.21.1-2.1.0.2.jar",
         "59d2a3fb3d6877e43018fd6a2b199d526074a864276a5f49091409a1cdc62fae"),
        ("HXF82T3G/versions/BtZKRp69/BiomesOPlenty-neoforge-1.21.1-21.1.0.14.jar",
         "5f3c8d752c2e0464eca8c9527d8ffe498129fd37a2fe86a266b64c98371763b1"),
    ):
        download(base + path, root / "mods" / path.rsplit("/", 1)[1], digest)
