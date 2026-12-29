package dev.xbpay;

/** 可直接展示给用户的业务错误。 */
public class AppException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public AppException(String message) {
        super(message);
    }
}
