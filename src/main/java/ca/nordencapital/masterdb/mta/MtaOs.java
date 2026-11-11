package ca.nordencapital.masterdb.mta;

import java.util.Arrays;
import java.util.Optional;

/**
 * The operating systems the MTA install supports, as in the old app's MTA
 * plans (ubuntu-22.04, ubuntu-24.04, almalinux-8/9/10). The user picks one;
 * the install checks the server's /etc/os-release against it before changing
 * anything. Stored by key: add, never rename.
 */
public enum MtaOs {
    UBUNTU_22_04("ubuntu-22.04", "Ubuntu 22.04", "ubuntu", "22.04"),
    UBUNTU_24_04("ubuntu-24.04", "Ubuntu 24.04", "ubuntu", "24.04"),
    ALMALINUX_8("almalinux-8", "AlmaLinux 8", "almalinux", "8"),
    ALMALINUX_9("almalinux-9", "AlmaLinux 9", "almalinux", "9"),
    ALMALINUX_10("almalinux-10", "AlmaLinux 10", "almalinux", "10");

    public static final MtaOs DEFAULT = ALMALINUX_9;

    private final String key;
    private final String label;
    private final String id;
    private final String version;

    MtaOs(String key, String label, String id, String version) {
        this.key = key;
        this.label = label;
        this.id = id;
        this.version = version;
    }

    public String key() {
        return key;
    }

    public String label() {
        return label;
    }

    /** /etc/os-release ID. */
    public String id() {
        return id;
    }

    /** Ubuntu: the exact VERSION_ID; AlmaLinux: the major version. */
    public String version() {
        return version;
    }

    public boolean ubuntu() {
        return id.equals("ubuntu");
    }

    public static Optional<MtaOs> byKey(String key) {
        return Arrays.stream(values()).filter(o -> o.key.equals(key)).findFirst();
    }

    /** Does an os-release ID / VERSION_ID (as read at Connect) match this choice? */
    public boolean matches(String osId, String versionId) {
        if (osId == null || versionId == null || !osId.equals(id)) {
            return false;
        }
        String v = ubuntu() ? versionId : versionId.split("\\.")[0];
        return v.equals(version);
    }
}
