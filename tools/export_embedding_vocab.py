"""Convert the EmbeddingGemma SentencePiece model to the Android token table."""
import argparse
from pathlib import Path
from tempfile import NamedTemporaryFile

from sentencepiece import sentencepiece_model_pb2 as spm

def export(source, destination):
    model = spm.ModelProto()
    model.ParseFromString(source.read_bytes())
    if not model.pieces:
        raise ValueError("The SentencePiece model has no vocabulary.")
    entry = spm.ModelProto.SentencePiece
    kinds = {entry.NORMAL: "N", entry.UNKNOWN: "U", entry.CONTROL: "C",
             entry.USER_DEFINED: "D", entry.UNUSED: "X", entry.BYTE: "B"}
    # Keep one record per token ID. The Android reader decodes backslash, tab and newline.
    with NamedTemporaryFile(dir=destination.parent, delete=False) as output:
        tmp = Path(output.name)
    try:
        with tmp.open("w", encoding="utf-8", newline="\n") as stream:
            for token in model.pieces:
                if "\r" in token.piece:
                    raise ValueError("A literal carriage return is unsupported by the Android token-table format.")
                piece = token.piece.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n")
                stream.write(f"{piece}\t{token.score:.9g}\t{kinds[token.type]}\n")
        tmp.replace(destination)
    finally:
        if tmp.exists():
            tmp.unlink()
    print(f"{len(model.pieces)} tokens written to {destination}")

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("model", type=Path)
    parser.add_argument("vocab", type=Path)
    args = parser.parse_args()
    export(args.model, args.vocab)
