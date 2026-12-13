using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;

namespace Partay.Client.Services;

/// <summary>
/// This PC's address on the local network (for example 192.168.1.149), so the QR code works on phones on the same
/// Wi-Fi without editing appsettings.json. Picks an IPv4 address of a connected adapter that has a gateway,
/// so virtual adapters (Docker, WSL, VPN) are left out.
/// </summary>
public static class LanAddress
{
    public static IPAddress? Find()
    {
        try
        {
            return NetworkInterface.GetAllNetworkInterfaces()
                .Where(n => n.OperationalStatus == OperationalStatus.Up
                            && n.NetworkInterfaceType is not (NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel))
                .Select(n => n.GetIPProperties())
                .Where(p => p.GatewayAddresses.Any(g => g.Address.AddressFamily == AddressFamily.InterNetwork
                                                       && !g.Address.Equals(IPAddress.Any)))
                .SelectMany(p => p.UnicastAddresses)
                .Select(a => a.Address)
                .FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork && IsPrivate(a));
        }
        catch (NetworkInformationException)
        {
            return null;
        }
    }

    /// <summary>
    /// The base URL guests should open. A configured URL wins. When the host's browser uses localhost, this PC's
    /// network address with the same port replaces it, because "localhost" on a phone is the phone itself.
    /// </summary>
    public static string GuestBaseUrl(string? configured, string browserBaseUri)
    {
        if (!string.IsNullOrWhiteSpace(configured))
        {
            return configured;
        }
        var uri = new Uri(browserBaseUri);
        if (!uri.IsLoopback || Find() is not { } ip)
        {
            return browserBaseUri;
        }
        return new UriBuilder(uri) { Scheme = Uri.UriSchemeHttp, Host = ip.ToString(), Port = uri.Scheme == Uri.UriSchemeHttps ? 5247 : uri.Port }.Uri.ToString();
    }

    private static bool IsPrivate(IPAddress ip)
    {
        var b = ip.GetAddressBytes();
        return b[0] == 10 || (b[0] == 172 && b[1] >= 16 && b[1] <= 31) || (b[0] == 192 && b[1] == 168);
    }
}
