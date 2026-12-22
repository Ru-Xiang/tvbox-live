package com.github.tvbox.osc.player;

import com.google.android.exoplayer2.PlaybackException;
import com.google.android.exoplayer2.upstream.HttpDataSource;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/** 只在本次恢复中排除确定性错误。源库刷新或用户重试后仍可重新验证。 */
public enum PlaybackFailure {
    NETWORK, TEMPORARY, PERMANENT, STALL, HTTP_PERMANENT, HTTP_TEMPORARY;

    public boolean permanent() { return this == PERMANENT || this == HTTP_PERMANENT; }
    public boolean responseReceived() { return this == HTTP_PERMANENT || this == HTTP_TEMPORARY; }

    /** Short placeholder clips must never be reopened by the automatic retry loop. */
    public static PlaybackFailure ended(boolean finiteClip) {
        return finiteClip ? PERMANENT : TEMPORARY;
    }

    public static PlaybackFailure http(int status) {
        switch (status) {
            case 400: case 401: case 403: case 404: case 405: case 410: case 415:
                return HTTP_PERMANENT;
            default:
                return HTTP_TEMPORARY;
        }
    }

    public static PlaybackFailure classify(Throwable error) {
        Throwable cause = error;
        for (int i = 0; cause != null && i < 12; i++, cause = cause.getCause()) {
            if (cause instanceof HttpDataSource.InvalidResponseCodeException)
                return http(((HttpDataSource.InvalidResponseCodeException) cause).responseCode);
            if (cause instanceof UnknownHostException || cause instanceof ConnectException
                    || cause instanceof SocketTimeoutException) return NETWORK;
        }
        if (!(error instanceof PlaybackException)) return TEMPORARY;
        switch (((PlaybackException) error).errorCode) {
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
            case PlaybackException.ERROR_CODE_TIMEOUT:
                return NETWORK;
            case PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND:
            case PlaybackException.ERROR_CODE_IO_NO_PERMISSION:
            case PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED:
            case PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE:
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES:
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED:
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED:
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED:
                return PERMANENT;
            default:
                return TEMPORARY;
        }
    }
}
