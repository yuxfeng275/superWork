"""会议 ASR worker 的 HTTP 层（FastAPI + uvicorn）。

与 backend `MeetingTranscriptionClient` 对齐的契约：

- ``GET  /healthz``           → ``{"ok": true}``（无需鉴权，供容器 healthcheck 使用）
- ``POST /v1/transcriptions`` → multipart 字段 ``audio``（必填，文件）与 ``hotword``（可选）；
  header ``X-Meeting-Token``（强制校验环境变量 ``MEETING_TOKEN``，未配置时 fail-closed 返 401）；
  上传大小受 ``MEETING_MAX_UPLOAD_MB``（默认 500 MB）限制，超限返 413；
  200 → ``{"durationMs":…,"model":…,"segments":[{"index","startMs","endMs","speaker","text"}]}``；
  错误 → ``{"error":{"code":…,"message":…}}``。

同步处理：模型推理可达数十分钟，超时由调用方控制；单进程内串行推理，避免模型实例并发叠加内存。
"""

from __future__ import annotations

import hmac
import logging
import math
import os
import tempfile
import threading
from pathlib import Path

from fastapi import Depends, FastAPI, File, Form, Header, Request, UploadFile
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from transcribe import TranscriptionEngine, TranscriptionError

logging.basicConfig(
    level=os.environ.get("LOG_LEVEL", "INFO"),
    format="%(asctime)s %(levelname)s %(name)s %(message)s",
)
logger = logging.getLogger("asr-worker")

app = FastAPI(title="meeting-asr-worker")

_CHUNK_SIZE = 1024 * 1024
DEFAULT_MAX_UPLOAD_MB = 500

_engine_lock = threading.Lock()
_transcription_lock = threading.Lock()
_engine: TranscriptionEngine | None = None


def require_token(x_meeting_token: str | None = Header(default=None)) -> None:
    """强制校验 MEETING_TOKEN（未配置或为空时默认拒绝）；比较用常量时间避免时序侧信道。"""
    expected = (os.environ.get("MEETING_TOKEN") or "").strip()
    if not expected or x_meeting_token is None or not hmac.compare_digest(
        x_meeting_token.encode("utf-8"), expected.encode("utf-8")
    ):
        raise TranscriptionError("UNAUTHORIZED", "无效的会议转写令牌", status_code=401)


def get_engine() -> TranscriptionEngine:
    """惰性加载模型管线（首次请求时构建，进程内复用）；测试用 dependency_overrides 注入 stub。"""
    global _engine
    if _engine is None:
        with _engine_lock:
            if _engine is None:
                from transcribe import FunasrEngine  # 延迟导入：契约测试不需要模型栈

                _engine = FunasrEngine()
    return _engine


@app.get("/healthz")
def healthz() -> dict[str, bool]:
    return {"ok": True}


@app.post("/v1/transcriptions", dependencies=[Depends(require_token)])
def create_transcription(
    audio: UploadFile = File(...),
    hotword: str | None = Form(default=None),
    engine: TranscriptionEngine = Depends(get_engine),
) -> JSONResponse:
    with tempfile.TemporaryDirectory(prefix="meeting-asr-") as workspace:
        source = persist_upload(audio, Path(workspace))
        logger.info(
            "开始转写：file=%s size=%s hotword=%s",
            audio.filename,
            source.stat().st_size,
            bool((hotword or "").strip()),
        )
        with _transcription_lock:
            result = engine.transcribe(source, hotword=(hotword or "").strip() or None)
    return JSONResponse(content=result.to_dict())


@app.exception_handler(TranscriptionError)
async def transcription_error_handler(request: Request, exc: TranscriptionError) -> JSONResponse:
    logger.warning("转写失败[%s]：%s", exc.code, exc.message)
    return error_response(exc.status_code, exc.code, exc.message)


@app.exception_handler(RequestValidationError)
async def validation_error_handler(request: Request, exc: RequestValidationError) -> JSONResponse:
    return error_response(400, "INVALID_REQUEST", format_validation_error(exc))


@app.exception_handler(Exception)
async def unexpected_error_handler(request: Request, exc: Exception) -> JSONResponse:
    logger.exception("转写服务内部错误")
    return error_response(500, "INTERNAL_ERROR", f"转写服务内部错误：{exc}"[:500])


def max_upload_bytes() -> int:
    raw = (os.environ.get("MEETING_MAX_UPLOAD_MB") or "").strip()
    if not raw:
        return DEFAULT_MAX_UPLOAD_MB * 1024 * 1024
    try:
        mb = float(raw)
    except ValueError as exc:
        raise TranscriptionError("INVALID_CONFIG", "MEETING_MAX_UPLOAD_MB 配置无效", status_code=500) from exc
    if not math.isfinite(mb) or mb <= 0:
        raise TranscriptionError("INVALID_CONFIG", "MEETING_MAX_UPLOAD_MB 必须为大于 0 的有限数值", status_code=500)
    limit = int(mb * 1024 * 1024)
    if limit <= 0:
        raise TranscriptionError("INVALID_CONFIG", "MEETING_MAX_UPLOAD_MB 过小", status_code=500)
    return limit


def persist_upload(upload: UploadFile, directory: Path, max_bytes: int | None = None) -> Path:
    """把上传流式落盘到本次请求的临时目录，保留扩展名便于 ffmpeg 探测，并在超限时中止并清理。"""
    limit = max_upload_bytes() if max_bytes is None else max_bytes
    destination = directory / f"input{upload_suffix(upload)}"
    written = 0
    try:
        with destination.open("wb") as handle:
            while chunk := upload.file.read(_CHUNK_SIZE):
                written += len(chunk)
                if written > limit:
                    raise TranscriptionError(
                        "PAYLOAD_TOO_LARGE",
                        f"上传音频超过大小上限（{limit} 字节）",
                        status_code=413,
                    )
                handle.write(chunk)
    except Exception:
        destination.unlink(missing_ok=True)
        raise
    return destination


def upload_suffix(upload: UploadFile) -> str:
    suffix = Path(upload.filename or "").suffix
    if not suffix or len(suffix) > 16 or not suffix[1:].isalnum():
        return ".bin"
    return suffix


def error_response(status_code: int, code: str, message: str) -> JSONResponse:
    return JSONResponse(status_code=status_code, content={"error": {"code": code, "message": message}})


def format_validation_error(exc: RequestValidationError) -> str:
    problems = []
    for error in exc.errors()[:3]:
        location = ".".join(str(part) for part in error.get("loc", ()) if part != "body")
        detail = str(error.get("msg", "invalid"))
        problems.append(f"{location}: {detail}" if location else detail)
    return "请求参数不合法：" + "；".join(problems) if problems else "请求参数不合法"
