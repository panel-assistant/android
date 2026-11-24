package android.app.admin;

import android.content.ComponentName;
import java.util.function.Supplier;

public final class TestDevicePolicyManager extends DevicePolicyManager {
    private final Supplier<Boolean> adminActive;

    public TestDevicePolicyManager(Supplier<Boolean> adminActive) {
        this.adminActive = adminActive;
    }

    @Override
    public boolean isAdminActive(ComponentName admin) {
        return adminActive.get();
    }
}
