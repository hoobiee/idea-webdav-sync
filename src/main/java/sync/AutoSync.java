package sync;

import java.io.IOException;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** The baseline is the last identical content of the selected categories on both sides. */
public final class AutoSync {
    private AutoSync() {}
    public enum Status { CURRENT, PENDING, UPLOADED, FIRST_SYNC, CLOUD_CHANGED, CONFLICT, DELETION, FAILED }
    public record Result(Status status, String baseline) {}

    public static Result check(WebDavClient client, String url, String user, String password,
                               ConfigStore store, String plugins, Set<SyncCategory> scope,
                               String baseline, BooleanSupplier mayUpload) throws IOException, InterruptedException {
        SyncCategory.requireSelection(scope);
        var remote = client.download(url, user, password);
        if (!remote.exists()) return new Result(Status.FIRST_SYNC, null);
        var cloud = remote.snapshot().filtered(scope);
        var local = store.exportSnapshot(plugins, scope);
        String here = local.fingerprint(), there = cloud.fingerprint();
        if (here.equals(there)) return new Result(Status.CURRENT, here);
        if (baseline == null || baseline.isBlank()) return new Result(Status.FIRST_SYNC, null);
        if (!there.equals(baseline)) {
            return new Result(here.equals(baseline) ? Status.CLOUD_CHANGED : Status.CONFLICT, baseline);
        }
        if (!local.files.keySet().containsAll(cloud.files.keySet())) return new Result(Status.DELETION, baseline);
        if (!mayUpload.getAsBoolean()) return new Result(Status.PENDING, baseline);
        try {
            client.upload(url, user, password, remote.snapshot().replacing(local, scope), remote);
        } catch (WebDavClient.ConflictException changed) {
            // Require a fresh agreement even if the cloud later returns to the old baseline.
            return new Result(Status.CONFLICT, null);
        }
        return new Result(Status.UPLOADED, here);
    }
}
