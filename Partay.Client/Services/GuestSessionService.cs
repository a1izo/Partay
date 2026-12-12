namespace Partay.Client.Services;

public class GuestSessionService
{
    public string? GuestId { get; private set; }
    public string? JoinCode { get; private set; }
    public string? Nickname { get; private set; }
    public string? PartyName { get; private set; }
    public bool IsAnonymous { get; private set; }

    /// <summary>US13: the vibe the host picked (the party theme). Sets the background every guest sees.</summary>
    public string? Vibe { get; private set; }

    public event Action? OnSessionChanged;

    public void SetSession(string joinCode, string guestId, string nickname, string? partyName = null,
        bool isAnonymous = false, string? vibe = null)
    {
        JoinCode = joinCode;
        GuestId = guestId;
        Nickname = nickname;
        PartyName = partyName;
        IsAnonymous = isAnonymous;
        Vibe = vibe;
        OnSessionChanged?.Invoke();
    }

    public void ClearSession()
    {
        JoinCode = null;
        GuestId = null;
        Nickname = null;
        PartyName = null;
        IsAnonymous = false;
        Vibe = null;
        OnSessionChanged?.Invoke();
    }
}