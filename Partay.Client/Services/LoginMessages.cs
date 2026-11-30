namespace Partay.Client.Services;

/// <summary>What the start page says when the host login fails. Codes come from the App Server callback.</summary>
public static class LoginMessages
{
    public static string? For(string? code) => code switch
    {
        null or "" => null,
        // UC1 3a: the host declines access on Spotify
        "denied" => "You cancelled the Spotify login. Tap Host with Spotify when you're ready.",
        // UC1 3b: the login link expired or was already used
        "expired" => "That login link expired or was already used. Please log in again.",
        // UC1 4a: no Premium
        "not_premium" => "Hosting needs Spotify Premium. This account is on Spotify Free.",
        // UC1 4b: not on the user list of the Partay developer app
        "not_allowed" => "This Spotify account can't host yet. While Partay is in Spotify's development mode, "
                         + "only accounts on the app's user list can host.",
        _ => "Spotify didn't answer. Please try again.",
    };
}
