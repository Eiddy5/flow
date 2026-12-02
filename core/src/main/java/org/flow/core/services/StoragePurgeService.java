package org.flow.core.services;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URI;
import java.nio.file.NoSuchFileException;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.flow.core.storages.FileAttributes;
import org.flow.core.storages.StorageContext;
import org.flow.core.storages.StorageInterface;

import io.micronaut.core.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;

/**
 * Maintenance service for orphaned execution storage. Resolves which
 * {@code <flow>/executions/} prefixes are in scope, then delegates per-file
 * date filtering and deletion to {@link StorageInterface#purgeByLastModified}.
 * <p>
 * Mirrors {@link ExecutionLogService} for logs: walks storage directly (no flow
 * repository) so it can reclaim files of flows that no longer exist.
 */
@Singleton
@Slf4j
public class StoragePurgeService {
    private final StorageInterface storageInterface;

    @Inject
    public StoragePurgeService(StorageInterface storageInterface) {
        this.storageInterface = storageInterface;
    }

    /**
     * Purges execution storage whose files fall within {@code [startDate, endDate]}.
     *
     * @param tenantId tenant identifier
     * @param flowId restrict to a single flow; {@code null} walks every flow under the tenant
     * @param startDate inclusive lower bound on file mtime
     * @param endDate inclusive upper bound on file mtime (acts as the in-flight guard)
     * @param dryRun when {@code true}, match but delete nothing
     */
    public StoragePurgeResult purgeByLastModified(
        @Nullable String tenantId,
        @Nullable String flowId,
        @Nullable ZonedDateTime startDate,
        @Nullable ZonedDateTime endDate,
        boolean dryRun) throws IOException {
        Instant startInstant = startDate == null ? null : startDate.toInstant();
        Instant endInstant = endDate == null ? null : endDate.toInstant();

        Aggregator agg = new Aggregator();
        if (flowId != null) {
            purgeFlow(tenantId, flowId, startInstant, endInstant, dryRun, agg);
        } else {
            URI rootUri = URI.create(StorageContext.FLOW_PROTOCOL + "/");
            for (FileAttributes child : safeList(tenantId, rootUri)) {
                if (!isFlowCandidate(child)) {
                    continue;
                }
                String childName = child.getFileName();
                URI executionsSubdir = URI.create(rootUri + childName + "/" + StorageContext.EXECUTIONS_DIR_NAME + "/");
                if (!safeList(tenantId, executionsSubdir).isEmpty()) {
                    purgeFlow(tenantId, childName, startInstant, endInstant, dryRun, agg);
                }
            }
        }

        return new StoragePurgeResult(agg.scanned, agg.purgedExecutions.size(), agg.deletedFiles);
    }

    /**
     * Purges a single flow's executions in one storage call. The shallow listing of {@code executions/}
     * before the purge call feeds the per-execution {@code scanned} counter so the caller can tell how
     * much work was looked at vs deleted; backends that override {@link StorageInterface#purgeByLastModified}
     * with a native primitive still benefit because the file-level walk happens inside the override.
     */
    private void purgeFlow(@Nullable String tenantId, String flowId,
        @Nullable Instant startDate, @Nullable Instant endDate, boolean dryRun, Aggregator agg) throws IOException {
        URI executionsPrefix = StorageContext.executionsRootUri(flowId);

        for (FileAttributes child : safeList(tenantId, executionsPrefix)) {
            if (child.getType() == FileAttributes.FileType.Directory) {
                agg.scanned++;
            }
        }

        List<URI> matched = storageInterface.purgeByLastModified(
            tenantId, executionsPrefix, startDate, endDate, dryRun
        );
        for (URI uri : matched) {
            StorageContext.extractExecutionId(uri).ifPresent(agg.purgedExecutions::add);
        }
        if (!dryRun) {
            agg.deletedFiles += matched.size();
        }
    }

    private static boolean isFlowCandidate(FileAttributes attrs) {
        return attrs.getType() == FileAttributes.FileType.Directory
            && !attrs.getFileName().startsWith(StorageContext.RESERVED_METADATA_DIR_PREFIX);
    }

    /**
     * Lists {@code uri} returning empty on missing paths and on any I/O error (logged at WARN).
     */
    private List<FileAttributes> safeList(@Nullable String tenantId, URI uri) {
        try {
            return storageInterface.list(tenantId, uri);
        } catch (FileNotFoundException | NoSuchFileException e) {
            return List.of();
        } catch (IOException e) {
            log.warn("Failed to list storage at '{}'; skipping this subtree.", uri, e);
            return List.of();
        }
    }

    /**
     * Result of a {@link #purgeByLastModified} run. {@code purgedCount} counts distinct execution IDs that
     * had at least one file in the window (or would in dry-run mode); {@code deletedFilesCount} is the
     * raw file count (always 0 in dry-run).
     */
    public record StoragePurgeResult(int scannedCount, int purgedCount, int deletedFilesCount) {
    }

    private static final class Aggregator {
        int scanned;
        int deletedFiles;
        final Set<String> purgedExecutions = new LinkedHashSet<>();
    }
}
