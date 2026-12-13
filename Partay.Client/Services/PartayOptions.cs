namespace Partay.Client.Services;

/// <summary>Settings from the "Partay" section of appsettings.json.</summary>
public class PartayOptions
{
    /// <summary>
    /// Where the browser opens the Spotify login. Must be 127.0.0.1, not localhost, so the redirect URI
    /// matches the one in the Spotify dashboard.
    /// </summary>
    public string AppServerPublicUrl { get; set; } = "http://127.0.0.1:8080/";

    /// <summary>
    /// Base URL in the QR code, for example http://192.168.1.20:5247/ so phones on the same Wi-Fi can open it.
    /// Empty = the address the host's browser is using, or this PC's Wi-Fi address when that is localhost.
    /// </summary>
    public string GuestJoinBaseUrl { get; set; } = "";
}
