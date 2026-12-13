package mini.lsp.protocol;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import mini.lsp.workspace.WorkspaceManager;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.FileEvent;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.WorkspaceService;

final class LspWorkspaceService implements WorkspaceService {

    private final WorkspaceManager workspace;

    LspWorkspaceService(WorkspaceManager workspace) {
        this.workspace = workspace;
    }

    @Override
    public void didChangeConfiguration(DidChangeConfigurationParams params) {
    }

    @Override
    public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
        List<FileEvent> changes = params.getChanges();
        if (changes == null || changes.isEmpty()) return;
        workspace.invalidateIndex();
    }

    @Override
    public CompletableFuture<Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>>> symbol(
            WorkspaceSymbolParams params) {
        try {
            return CompletableFuture.completedFuture(
                    Either.forLeft(workspace.workspaceSymbols(params.getQuery())));
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }
    }

    @Override
    public CompletableFuture<Object> executeCommand(org.eclipse.lsp4j.ExecuteCommandParams params) {
        return CompletableFuture.completedFuture(null);
    }
}
