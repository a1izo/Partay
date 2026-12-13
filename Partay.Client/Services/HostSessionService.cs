using Microsoft.AspNetCore.Components.Server.ProtectedBrowserStorage;

namespace Partay.Client.Services;

/// <summary>
/// The logged-in Party Host and the party they run, for one user circuit.
/// Kept in protected (encrypted) session storage so a page reload in the same tab keeps the host logged in.
/// The host session id never shows in the page or the URL.
/// </summary>
public class HostSessionService(ProtectedSessionStorage storage)
{
    private const string Key = "partay.host";
    private bool loaded;

    public string? HostSessionId { get; private set; }
    public string? DisplayName { get; private set; }
    public HostParty? Party { get; private set; }

    /// <summary>The vibe picked on the create page before the party exists, so the background can preview it.</summary>
    public string? PreviewVibe { get; private set; }

    /// <summary>The vibe the background shows: the party's, or the one being picked.</summary>
    public string? CurrentVibe => Party?.Vibe ?? PreviewVibe;

    public bool IsSignedIn => !string.IsNullOrEmpty(HostSessionId);

    public void SetPreviewVibe(string vibe)
    {
        PreviewVibe = vibe;
        OnChanged?.Invoke();
    }

    public event Action? OnChanged;

    /// <summary>Reads the stored host once per circuit. Call from OnInitializedAsync before reading the state.</summary>
    public async Task LoadAsync()
    {
        if (loaded)
        {
            return;
        }
        loaded = true;
        try
        {
            var stored = await storage.GetAsync<Stored>(Key);
            if (stored.Success && stored.Value is { } s)
            {
                HostSessionId = s.HostSessionId;
                DisplayName = s.DisplayName;
                Party = s.Party;
            }
        }
        catch (System.Security.Cryptography.CryptographicException)
        {
            // Stored with an old key (the server restarted). Start again.
            await storage.DeleteAsync(Key);
        }
    }

    public async Task SignInAsync(HostProfile profile)
    {
        HostSessionId = profile.HostSessionId;
        DisplayName = profile.DisplayName;
        Party = null;
        await SaveAsync();
    }

    public async Task SetPartyAsync(HostParty party)
    {
        Party = party;
        PreviewVibe = null;
        await SaveAsync();
    }

    /// <summary>US12: the party has ended. The host stays signed in and can start a new one.</summary>
    public async Task ClearPartyAsync()
    {
        Party = null;
        await SaveAsync();
    }

    public async Task SignOutAsync()
    {
        HostSessionId = null;
        DisplayName = null;
        Party = null;
        await storage.DeleteAsync(Key);
        OnChanged?.Invoke();
    }

    private async Task SaveAsync()
    {
        await storage.SetAsync(Key, new Stored(HostSessionId, DisplayName, Party));
        OnChanged?.Invoke();
    }

    private sealed record Stored(string? HostSessionId, string? DisplayName, HostParty? Party);
}

/// <summary>The party the host just created. PlaylistUrl is null when Spotify failed (UC1 6a).</summary>
public sealed record HostParty(string JoinCode, string Name, string Vibe, string? PlaylistUrl);
