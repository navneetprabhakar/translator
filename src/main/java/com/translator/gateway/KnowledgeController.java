package com.translator.gateway;

import com.translator.onboarding.CatalogSuggestions;
import com.translator.rag.VectorIndex;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/** Metadata suggestions and owner-granted document indexing.
 * @author navneet.prabhakar
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}")
public record KnowledgeController(SecurityContextResolver resolver, CatalogSuggestions suggestions, VectorIndex vectors) {
    private RequestSecurityContext steward(String workspace,Authentication auth) {
        var ctx=resolver.resolve(auth);
        if (!ctx.workspaceId().equals(workspace)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (!ctx.roles().contains("WORKSPACE_ADMIN") && !ctx.roles().contains("STEWARD"))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return ctx;
    }

    @GetMapping("/connections/{connection}/resolve")
    public CatalogSuggestions.Resolution resolve(@PathVariable String workspaceId,@PathVariable String connection,
                                                  @RequestParam String name,Authentication auth) {
        return suggestions.resolve(steward(workspaceId,auth),connection,name);
    }

    @PostMapping("/connections/{connection}/relationships")
    public List<CatalogSuggestions.Candidate> relationships(@PathVariable String workspaceId,@PathVariable String connection,
                                                            @RequestBody Map<String,String> mappings,Authentication auth) {
        return suggestions.suggest(steward(workspaceId,auth),connection,mappings);
    }

    @PostMapping("/connections/{connection}/descriptions")
    public int describe(@PathVariable String workspaceId,@PathVariable String connection,@RequestParam String source,
                        @RequestParam String field,@RequestParam int expectedRevision,Authentication auth) {
        return suggestions.describe(steward(workspaceId,auth),connection,source,field,expectedRevision);
    }

    @PostMapping("/documents/{document}/index")
    public VectorIndex.Batch workspaceIndex(@PathVariable String workspaceId,@PathVariable String document,Authentication auth) {
        return vectors.index(steward(workspaceId,auth),false,document);
    }

    @PostMapping("/tenant/documents/{document}/index")
    public VectorIndex.Batch tenantIndex(@PathVariable String workspaceId,@PathVariable String document,Authentication auth) {
        return vectors.index(steward(workspaceId,auth),true,document);
    }
}
