package dk.via.partay.app.error;

/** 403 because the Spotify account is not Premium (UC1 4a). Kept apart from other 403s so the client can say why. */
public class NotPremiumException extends ForbiddenException {
    public NotPremiumException(String message) {
        super(message);
    }
}
