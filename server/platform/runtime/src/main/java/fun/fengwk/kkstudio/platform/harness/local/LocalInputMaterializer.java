package fun.fengwk.kkstudio.platform.harness.local;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import fun.fengwk.kkstudio.common.error.DomainErrorCode;
import fun.fengwk.kkstudio.common.error.DomainException;
import fun.fengwk.kkstudio.harness.local.LocalTurnGateway;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan.Input;
import fun.fengwk.kkstudio.harness.local.LocalTurnPlan.InputType;
import fun.fengwk.kkstudio.platform.harness.access.ExecutionLookup.Execution;
import fun.fengwk.kkstudio.platform.harness.model.ProviderResourceMaterializer;
import fun.fengwk.kkstudio.platform.storage.ReadDeadline;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadInterruptedException;
import fun.fengwk.kkstudio.platform.storage.error.StorageReadTimeoutException;
import fun.fengwk.kkstudio.platform.storage.service.SessionBlobRefManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobContentService;
import fun.fengwk.kkstudio.platform.storage.service.StorageBlobManager;
import fun.fengwk.kkstudio.platform.storage.service.StorageFileGrants;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlob;
import fun.fengwk.kkstudio.platform.storage.service.model.StorageBlobState;
import fun.fengwk.kkstudio.platform.temp.ExecutionTempPublisher;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceipt;
import fun.fengwk.kkstudio.platform.temp.TempUploadReceiptRepository;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Resolves accepted local-turn inputs into text and execution-managed Temp entries. */
@Component
public final class LocalInputMaterializer {
  private static final Duration READ_BUDGET = Duration.ofSeconds(30);
  private static final long MAX_BLOB_BYTES = ProviderResourceMaterializer.maxInlineBlobBytes();

  private final StorageBlobManager blobs;
  private final StorageBlobContentService blobContents;
  private final ExecutionTempPublisher temp;
  private final SessionBlobRefManager refs;
  private final TempUploadReceiptRepository tempReceipts;
  private final StorageFileGrants fileGrants;

  public LocalInputMaterializer(
      StorageBlobManager blobs,
      StorageBlobContentService blobContents,
      ExecutionTempPublisher temp,
      SessionBlobRefManager refs,
      TempUploadReceiptRepository tempReceipts,
      StorageFileGrants fileGrants) {
    this.blobs = Objects.requireNonNull(blobs, "blobs");
    this.blobContents = Objects.requireNonNull(blobContents, "blobContents");
    this.temp = Objects.requireNonNull(temp, "temp");
    this.refs = Objects.requireNonNull(refs, "refs");
    this.fileGrants = Objects.requireNonNull(fileGrants, "fileGrants");
    this.tempReceipts = Objects.requireNonNull(tempReceipts, "tempReceipts");
  }

  /**
   * Materializes an immutable accepted USER input snapshot outside a database transaction. Resource
   * payload bytes are streamed directly to managed Temp, bounded by the authoritative blob size (at
   * most the provider's existing 100 MiB inline-blob limit) and a 30 second read deadline. Temp
   * upload receipts are host-managed already and are never read from the host here.
   */
  PostgresqlLocalTurnJournal.Prepared<LocalTurnGateway.Input> materialize(
      Execution execution, List<Input> inputs) {
    Objects.requireNonNull(execution, "execution");
    Objects.requireNonNull(inputs, "inputs");
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Local input materialization must run outside a transaction");
    }
    List<String> textParts = new ArrayList<>();
    List<LocalTurnGateway.Temp> entries = new ArrayList<>();
    List<Input> sources = new ArrayList<>();
    for (Input input : inputs) {
      Objects.requireNonNull(input, "input");
      int prior = entries.size();
      switch (input.type()) {
        case TEXT -> textParts.add(input.value());
        case RESOURCE -> materializeResource(execution, input, textParts, entries);
        case TEMP -> materializeTemp(execution, input, textParts, entries);
      }
      if (entries.size() > prior) {
        sources.add(input);
      }
    }
    return new PostgresqlLocalTurnJournal.Prepared<>(
        new LocalTurnGateway.Input(String.join("\n", textParts), entries), List.copyOf(sources));
  }

  /**
   * Rechecks that every referenced input still belongs to this execution. Call while the Journal's
   * final validation lock is held; this method performs metadata reads only, never host or blob
   * I/O.
   */
  public boolean ownsResources(Execution execution, List<Input> inputs) {
    Objects.requireNonNull(execution, "execution");
    Objects.requireNonNull(inputs, "inputs");
    for (Input input : inputs) {
      if (input == null) {
        return false;
      }
      switch (input.type()) {
        case TEXT -> {}
        case RESOURCE -> {
          Long blobId = fileGrants.resolve(input.fileToken()).orElse(null);
          if (blobId == null || !refs.contains(execution.session(), blobId)) {
            return false;
          }
          StorageBlob blob = blobs.getBlob(blobId);
          if (!active(blob)) {
            return false;
          }
        }
        case TEMP -> {
          if (acceptedTemp(execution, input).isEmpty()) {
            return false;
          }
        }
      }
    }
    return true;
  }

  private void materializeResource(
      Execution execution,
      Input input,
      List<String> textParts,
      List<LocalTurnGateway.Temp> entries) {
    Long blobId = fileGrants.resolve(input.fileToken()).orElse(null);
    // Check ownership before looking up global blob metadata to avoid probing arbitrary blob IDs.
    if (blobId == null || !refs.contains(execution.session(), blobId)) {
      unavailable(textParts, "resource " + input.value());
      return;
    }
    StorageBlob blob = blobs.getBlob(blobId);
    if (!active(blob) || blob.getSizeBytes() > MAX_BLOB_BYTES) {
      unavailable(textParts, "resource " + input.value());
      return;
    }
    String filename = "resource-" + blobId;
    var target = execution.tempTarget();
    try {
      ExecutionTempPublisher.Publication publication =
          blobContents.withBlobStream(
              blobId,
              ReadDeadline.after(READ_BUDGET),
              stream -> {
                // Ownership can be released while S3 is being read; recheck at the host-write edge.
                if (!refs.contains(execution.session(), blobId)) {
                  return null;
                }
                return temp.publish(
                    target,
                    filename,
                    stream,
                    blob.getSizeBytes(),
                    blob.getSha256(),
                    blob.getMediaType());
              });
      if (publication == null) {
        unavailable(textParts, "resource " + input.value());
        return;
      }
      entries.add(new LocalTurnGateway.Temp(publication.entryId(), publication.filename()));
      textParts.add("Attached file: " + publication.filename());
    } catch (NoSuchKeyException | StorageReadTimeoutException unavailable) {
      unavailable(textParts, "resource " + input.value());
    } catch (DomainException error) {
      if ("TEMP_PUBLISH_REJECTED".equals(error.reason())
          || error.code() == DomainErrorCode.NOT_FOUND && "blob".equals(error.resource())) {
        unavailable(textParts, "resource " + input.value());
        return;
      }
      throw error;
    } catch (StorageReadInterruptedException error) {
      Thread.currentThread().interrupt();
      throw DomainException.unavailable(
          "LOCAL_INPUT_READ_INTERRUPTED",
          "Local-turn input materialization was interrupted",
          error);
    }
  }

  private void materializeTemp(
      Execution execution,
      Input input,
      List<String> textParts,
      List<LocalTurnGateway.Temp> entries) {
    Optional<TempUploadReceipt> receipt = acceptedTemp(execution, input);
    if (receipt.isEmpty()) {
      unavailable(textParts, "attachment " + input.receiptId());
      return;
    }
    TempUploadReceipt.Registration registration = receipt.get().registration();
    // The filename comes exclusively from the immutable host publication receipt, never the plan.
    entries.add(new LocalTurnGateway.Temp(registration.managedEntryId(), registration.filename()));
    textParts.add("Attached file: " + registration.filename());
  }

  private Optional<TempUploadReceipt> acceptedTemp(Execution execution, Input input) {
    if (input.type() != InputType.TEMP || input.receiptId() == null) {
      return Optional.empty();
    }
    // The caller supplies an accepted user input or history snapshot, not a client receipt ID.
    Optional<TempUploadReceipt> active = tempReceipts.findActive(input.receiptId());
    if (active.isEmpty()) {
      return Optional.empty();
    }
    TempUploadReceipt receipt = active.get();
    TempUploadReceipt.Registration registration = receipt.registration();
    TempUploadReceipt.Binding binding = registration.binding();
    if (!execution.session().equals(receipt.consumedBySessionId())
        || !binding.userId().equals(execution.actor())
        || !binding.spaceId().equals(execution.space())
        || !binding.environmentId().equals(execution.environment())
        || !binding.cwd().equals(execution.cwd())) {
      return Optional.empty();
    }
    return active;
  }

  private static boolean active(StorageBlob blob) {
    return blob != null && blob.getState() == StorageBlobState.ACTIVE;
  }

  private static void unavailable(List<String> textParts, String label) {
    textParts.add("[Unavailable attachment: " + label + "]");
  }
}
