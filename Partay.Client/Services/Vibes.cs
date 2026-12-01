namespace Partay.Client.Services;

/// <summary>
/// The party vibes (feature 14, US13). A vibe sets the background colours every guest sees.
/// Colours come from the "Party theme" variable modes in the Figma design file.
/// The App Server stores the vibe name as the party theme.
/// </summary>
public static class Vibes
{
    public sealed record Vibe(string Name, string Bg, string Glow1, string Glow2, string Glow3);

    public static readonly IReadOnlyList<Vibe> All =
    [
        new("Night out", "#0c0b10", "#6b54ca", "#3b5cd9", "#8c4d99"),
        new("Birthday", "#120a10", "#ff6fa3", "#ffa36b", "#b55ad6"),
        new("Chill", "#070d12", "#2f9e9a", "#3a6fd1", "#5d6fc9"),
        new("Summer", "#140b08", "#ff7a45", "#ffc24a", "#ff4f7b"),
        new("Rave", "#07070c", "#1fcf95", "#8a3cff", "#ff3dbe"),
        new("Cozy winter", "#0e0a0a", "#c2414b", "#2f7a5a", "#d9a35b"),
    ];

    public static Vibe Default => All[0];

    public static Vibe Find(string? name) =>
        All.FirstOrDefault(v => string.Equals(v.Name, name, StringComparison.OrdinalIgnoreCase)) ?? Default;

    /// <summary>CSS custom properties for the layout background.</summary>
    public static string CssVariables(Vibe v) =>
        $"--bg:{v.Bg};--glow-1:{v.Glow1};--glow-2:{v.Glow2};--glow-3:{v.Glow3};";
}
