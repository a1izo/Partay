package dk.via.partay.data.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;

import java.util.Arrays;
import java.util.List;

@Embeddable
public class PartyRules {

    private static final String SEPARATOR = ",";

    @Column(name = "rule_theme", nullable = false, length = 500)
    private String theme;

    @Column(name = "rule_explicit_filter", nullable = false)
    private boolean explicitFilter;

    @Column(name = "rule_song_limit", nullable = false)
    private int songLimitPerGuest;

    @Column(name = "rule_is_private", nullable = false)
    private boolean isPrivate;

    protected PartyRules() {
    }

    public PartyRules(List<String> theme, boolean explicitFilter, int songLimitPerGuest, boolean isPrivate) {
        this.theme = String.join(SEPARATOR, theme);
        this.explicitFilter = explicitFilter;
        this.songLimitPerGuest = songLimitPerGuest;
        this.isPrivate = isPrivate;
    }

    public List<String> getTheme() { return theme.isEmpty() ? List.of() : Arrays.asList(theme.split(SEPARATOR)); }
    public boolean isExplicitFilter() { return explicitFilter; }
    public int getSongLimitPerGuest() { return songLimitPerGuest; }
    public boolean isPrivate() { return isPrivate; }
}
