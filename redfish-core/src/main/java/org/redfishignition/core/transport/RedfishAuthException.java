package org.redfishignition.core.transport;

import java.util.List;

/**
 * Authentication failed and the one permitted re-authentication did not
 * fix it (or session creation itself was refused). The client never
 * loops on credentials: lockout policies on real controllers punish
 * guessing loops, so this surfaces immediately and the poll engine
 * backs off.
 */
public class RedfishAuthException extends RedfishHttpException {

    public RedfishAuthException(int status, String path, String errorCode, String errorMessage,
                                List<ExtendedInfo> extendedInfo) {
        super(status, path, errorCode, errorMessage, extendedInfo);
    }

    public RedfishAuthException(String message) {
        super(401, "", null, message, List.of());
    }
}
