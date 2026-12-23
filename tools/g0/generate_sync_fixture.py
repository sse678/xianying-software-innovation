import argparse
import hashlib
import json
import shutil
import subprocess
from pathlib import Path


def _tool(name: str) -> str:
    executable = shutil.which(name)
    if executable is None:
        raise RuntimeError(f"required tool not found: {name}")
    return executable


def _sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _run(command: list[str]):
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(result.stderr.strip() or "ffmpeg failed")


def _common_output(output: Path, video_codec: str = "libx264"):
    return [
        "-c:v",
        video_codec,
        "-preset",
        "veryfast",
        "-crf",
        "18",
        "-pix_fmt",
        "yuv420p",
        "-flags:v",
        "+bitexact",
        "-threads",
        "1",
        "-map_metadata",
        "-1",
        "-fflags",
        "+bitexact",
        str(output),
    ]


def _generate_sync(ffmpeg: str, output: Path):
    video_filter = (
        "[0:v]drawbox=x=0:y=0:w=iw:h=ih:color=white:t=fill:"
        "enable='between(t,1,1.1)+between(t,4,4.1)+between(t,7,7.1)',"
        "format=yuv420p[v];"
        "[1:a]adelay=1000:all=1[a1];"
        "[2:a]adelay=4000:all=1[a2];"
        "[3:a]adelay=7000:all=1[a3];"
        "[a1][a2][a3]amix=inputs=3:normalize=0,"
        "apad=pad_dur=8,atrim=duration=8,asetpts=PTS-STARTPTS[a]"
    )
    command = [
        ffmpeg,
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-fflags",
        "+bitexact",
        "-f",
        "lavfi",
        "-i",
        "color=c=black:s=720x1280:r=30:d=8",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=1000:sample_rate=48000:duration=0.2",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=1000:sample_rate=48000:duration=0.2",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=1000:sample_rate=48000:duration=0.2",
        "-filter_complex",
        video_filter,
        "-map",
        "[v]",
        "-map",
        "[a]",
        "-r",
        "30",
        "-c:a",
        "aac",
        "-b:a",
        "128k",
        "-ar",
        "48000",
        "-ac",
        "2",
        "-flags:a",
        "+bitexact",
        *_common_output(output),
    ]
    _run(command)


def _generate_normalization(ffmpeg: str, output: Path):
    command = [
        ffmpeg,
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-fflags",
        "+bitexact",
        "-f",
        "lavfi",
        "-i",
        "testsrc2=size=1280x720:rate=25:duration=3",
        "-itsoffset",
        "0.25",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=440:sample_rate=44100:duration=2.75",
        "-map",
        "0:v",
        "-map",
        "1:a",
        "-r",
        "25",
        "-c:a",
        "aac",
        "-b:a",
        "96k",
        "-ar",
        "44100",
        "-ac",
        "2",
        "-flags:a",
        "+bitexact",
        "-copyts",
        *_common_output(output),
    ]
    _run(command)


def _probe(path: Path) -> dict:
    ffprobe = _tool("ffprobe")
    result = subprocess.run(
        [
            ffprobe,
            "-v",
            "error",
            "-print_format",
            "json",
            "-show_format",
            "-show_streams",
            str(path),
        ],
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        raise RuntimeError(result.stderr.strip() or "ffprobe failed")
    return json.loads(result.stdout)


def _streams(probe: dict):
    video = next(s for s in probe["streams"] if s["codec_type"] == "video")
    audio = next(s for s in probe["streams"] if s["codec_type"] == "audio")
    return video, audio


def _fixture_record(path: Path, expected: dict) -> dict:
    probe = _probe(path)
    video, audio = _streams(probe)
    return {
        "fileSize": path.stat().st_size,
        "sha256": _sha256(path),
        "spec": {
            "durationSeconds": round(float(probe["format"]["duration"]), 3),
            "videoCodec": video["codec_name"],
            "width": video["width"],
            "height": video["height"],
            "frameRate": video["avg_frame_rate"],
            "audioCodec": audio["codec_name"],
            "sampleRate": int(audio["sample_rate"]),
            "audioStartSeconds": round(float(audio.get("start_time", 0)), 3),
            "expectedKind": expected["kind"],
        },
    }


def generate_fixtures(output_dir: Path) -> dict:
    output_dir = Path(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    ffmpeg = _tool("ffmpeg")

    sync = output_dir / "sync_markers.mp4"
    normalization = output_dir / "normalization_source.mp4"
    _generate_sync(ffmpeg, sync)
    _generate_normalization(ffmpeg, normalization)

    manifest = {
        "schemaVersion": "1.0.0",
        "fixtures": {
            sync.name: _fixture_record(sync, {"kind": "SYNC_MARKERS"}),
            normalization.name: _fixture_record(
                normalization,
                {"kind": "NORMALIZATION_SOURCE"},
            ),
        },
    }
    (output_dir / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
        newline="\n",
    )
    return manifest


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Generate deterministic G0 media fixtures")
    parser.add_argument("output", type=Path)
    try:
        args = parser.parse_args(argv)
    except SystemExit as error:
        return 2 if error.code != 0 else 0
    manifest = generate_fixtures(args.output)
    print(json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
