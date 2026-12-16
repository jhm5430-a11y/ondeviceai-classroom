"""Install the Android libraries and models used by both apps. Python 3.8+."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import tarfile
import tempfile
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
GITHUB = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
CAM_NAME = "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"
CAM_URL = ("https://huggingface.co/csukuangfj/speaker-embedding-models/resolve/"
           "0743f301363dec56491a490f6d6cbc9d67f9a3bf/" + CAM_NAME)
MOON = "sherpa-onnx-moonshine-tiny-ko-quantized-2026-02-27"
SEG = "sherpa-onnx-pyannote-segmentation-3-0"
JNI = "jniLibs/arm64-v8a/"
X64 = "jniLibs/x86_64/"
BOTH = ("student", "teacher")
# For archives each entry maps an exact member to an app path and its SHA-256.
PACKAGES = [
    (GITHUB + "v1.13.2/sherpa-onnx-v1.13.2-android.tar.bz2",
     "fc4d17941152941a883b0cfabfc9acac118682324e9f97df6c1ae1360bc7bc8e", BOTH,
     [("./" + JNI + name, JNI + name, digest) for name, digest in (
         ("libonnxruntime.so", "4d2318b3849abb8862133d3068fc7e807ed8b2671cc6d83657fff2fcb9e1caad"),
         ("libsherpa-onnx-c-api.so", "ec09f16e2e5043898d4dd18ec5c316310a39b7ca74ce4db0a33a3b945790e2ab"),
         ("libsherpa-onnx-cxx-api.so", "e330684b081ded3d3d694df44abce6de313ccee82e119121d2ea342e5ce0e3d2"),
         ("libsherpa-onnx-jni.so", "fc072f201dc1923ee98b594eb61c796b538ef087f7f18d08dcfdf0565167a8bd"))]
     + [("./" + X64 + name, X64 + name, digest) for name, digest in (
         ("libonnxruntime.so", "2328d9481be5869dd8c4be96eb57b38a0105db17f1fe696a903c02a0988f0bd9"),
         ("libsherpa-onnx-c-api.so", "3fea6fe8f81a01e621a885ebcffdb312fe9612e74c6e0352917cfdc7d909e199"),
         ("libsherpa-onnx-cxx-api.so", "36aab84e1ffa80ceae741b97b8fc759f194707accf5ed3711e19368b23de8300"),
         ("libsherpa-onnx-jni.so", "4070645480f59bbc4990117f3587d48c891947671f5f0d979a771fd8a4c5d73c"))]),
    (GITHUB + "asr-models/" + MOON + ".tar.bz2",
     "d3b6c5390a7859c9ef20ff4f20b0766fcbad1dc06c0f509fe4840a3a302112dc", BOTH,
     [(MOON + "/" + name, "assets/moonshine_ko/" + name, digest) for name, digest in (
         ("decoder_model_merged.ort", "95aa9f2e764b80625d2889d6ec9f05c965808e540ac50c16abd10c7ea33fe44b"),
         ("encoder_model.ort", "947260d46252f48eada86a34986b3f70c01d68a343959949a77375b94debd055"),
         ("tokens.txt", "2870d843e14c1e187bf1913a521562a63b53933814bd7f2145120468f494a049"))]),
    (GITHUB + "asr-models/silero_vad.onnx",
     "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6", BOTH,
     [(None, "assets/silero_vad.onnx", "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6")]),
    (CAM_URL, "aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2", BOTH,
     [(None, "assets/speaker_campp.onnx", "aa3cfc16963a10586a9393f5035d6d6b57e98d358b347f80c2a30bf4f00ceba2")]),
    (GITHUB + "speaker-segmentation-models/" + SEG + ".tar.bz2",
     "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488", ("student",),
     [(SEG + "/model.int8.onnx", "assets/pyannote_seg3_int8.onnx", "d582f4b4c6b48205de7e0643c57df0df5615a3c176189be3fc461e9d18827b5d")]),
]

def digest_of(path):
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(block)
    return sha.hexdigest()

def write_checked(reader, dest, expected):
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False) as output:
        tmp = Path(output.name)
    try:
        with tmp.open("wb") as output:
            shutil.copyfileobj(reader, output, 1024 * 1024)
        if digest_of(tmp) != expected:
            raise ValueError("SHA-256 mismatch: " + dest.name)
        os.replace(tmp, dest)
    finally:
        if tmp.exists():
            tmp.unlink()

def install(cache, url, archive_hash, roles, entries):
    pending = {}
    for member, relative, sha in entries:
        for role in roles:
            dest = ROOT / role / "app/src/main" / relative
            if not dest.is_file() or digest_of(dest) != sha:
                pending.setdefault(member, []).append((dest, sha))
    if not pending:
        return
    cache.mkdir(parents=True, exist_ok=True)
    local = cache / url.rsplit("/", 1)[-1]
    if not local.is_file() or digest_of(local) != archive_hash:
        print("Downloading", local.name, flush=True)
        request = Request(url, headers={"User-Agent": "ondeviceai-classroom-asset-setup"})
        with urlopen(request, timeout=120) as response:
            write_checked(response, local, archive_hash)
    if None in pending:
        for dest, sha in pending[None]:
            with local.open("rb") as stream:
                write_checked(stream, dest, sha)
        return
    with tarfile.open(local, "r:bz2") as archive:
        for name, targets in pending.items():
            member = archive.getmember(name)
            if not member.isfile():
                raise ValueError("Expected a regular file: " + name)
            for dest, sha in targets:
                with archive.extractfile(member) as stream:
                    write_checked(stream, dest, sha)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, default=ROOT / ".asset-cache")
    args = parser.parse_args()
    for url, checksum, roles, entries in PACKAGES:
        install(args.cache, url, checksum, roles, entries)
    print("Verified Android runtime assets for student and teacher.")

if __name__ == "__main__":
    main()
