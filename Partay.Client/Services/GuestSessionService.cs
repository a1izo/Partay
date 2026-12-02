namespace Partay.Client.Services;

public class GuestSessionService
{
    public string? GuestId { get; private set; }
    public string? JoinCode { get; private set; }
    public string? Nickname { get; private set; }
    public string? PartyName { get; private set; }
    public bool IsAnonymous { get; private set; }

    public event Action? OnSessionChanged;

    public void SetSession(string joinCode, string guestId, string nickname, string? partyName = null,
        bool isAnonymous = false)
    {
        JoinCode = joinCode;
        GuestId = guestId;
        Nickname = nickname;
        PartyName = partyName;
        IsAnonymous = isAnonymous;
        OnSessionChanged?.Invoke();
    }

    public void ClearSession()
    {
        JoinCode = null;
        GuestId = null;
        Nickname = null;
        PartyName = null;
        IsAnonymous = false;
        OnSessionChanged?.Invoke();
    }
}