namespace Partay.Client.Services;

public class GuestSessionService
{
    public string? GuestId { get; private set; }
    public string? JoinCode { get; private set; }
    public string? Nickname { get; private set; }

    public event Action? OnSessionChanged;

    public void SetSession(string joinCode, string guestId, string nickname)
    {
        JoinCode = joinCode;
        GuestId = guestId;
        Nickname = nickname;
        OnSessionChanged?.Invoke();
    }

    public void ClearSession()
    {
        JoinCode = null;
        GuestId = null;
        Nickname = null;
        OnSessionChanged?.Invoke();
    }
}