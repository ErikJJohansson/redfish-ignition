package org.redfishignition.core.transport;

import java.util.List;

/**
 * The service answered with a non-success HTTP status. Carries the
 * Redfish error body when the service provided one (DSP0266 error
 * shape: {@code error.code}, {@code error.message} and
 * {@code @Message.ExtendedInfo}), so diagnostics can show what the
 * controller actually said instead of a bare status code.
 */
public class RedfishHttpException extends RedfishException {

    /** One {@code @Message.ExtendedInfo} entry. Any field may be null. */
    public record ExtendedInfo(String messageId, String message, String severity, String resolution) {
    }

    private final int status;
    private final String path;
    private final String errorCode;
    private final String errorMessage;
    private final List<ExtendedInfo> extendedInfo;

    public RedfishHttpException(int status, String path, String errorCode, String errorMessage,
                                List<ExtendedInfo> extendedInfo) {
        super(classify(status), describe(status, path, errorCode, errorMessage, extendedInfo));
        this.status = status;
        this.path = path;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.extendedInfo = extendedInfo == null ? List.of() : List.copyOf(extendedInfo);
    }

    static ErrorClass classify(int status) {
        if (status == 401 || status == 403) {
            return ErrorClass.AUTH;
        }
        if (status >= 500) {
            return ErrorClass.HTTP_5XX;
        }
        if (status >= 400) {
            return ErrorClass.HTTP_4XX;
        }
        return ErrorClass.PROTOCOL;
    }

    private static String describe(int status, String path, String code, String message,
                                   List<ExtendedInfo> extended) {
        StringBuilder sb = new StringBuilder("HTTP ").append(status).append(" for ").append(path);
        if (code != null && !code.isBlank()) {
            sb.append(" [").append(code).append(']');
        }
        if (message != null && !message.isBlank()) {
            sb.append(": ").append(message);
        }
        if (extended != null) {
            for (ExtendedInfo info : extended) {
                if (info.message() != null && !info.message().isBlank()) {
                    sb.append(" | ").append(info.message());
                }
            }
        }
        return sb.toString();
    }

    public int status() {
        return status;
    }

    public String path() {
        return path;
    }

    /** Redfish {@code error.code}, or null when the body had none. */
    public String errorCode() {
        return errorCode;
    }

    /** Redfish {@code error.message}, or null when the body had none. */
    public String errorMessage() {
        return errorMessage;
    }

    public List<ExtendedInfo> extendedInfo() {
        return extendedInfo;
    }

    public boolean isNotFound() {
        return status == 404;
    }
}
