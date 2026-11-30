package com.nori.ai.gateway.core;

import com.nori.ai.gateway.core.authz.*;
import com.nori.ai.gateway.core.plan.*;
import com.nori.ai.gateway.core.registry.*;
import com.nori.ai.gateway.core.scope.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class AuthenticatedSelfReadTest {
    private final VerifiedSystemScope scope=new VerifiedSystemScope(OwnerSystem.TC,"service",new ActorRef("7"),"7",Set.of(),"a".repeat(64),Instant.EPOCH,Instant.parse("2099-01-01T00:00:00Z"),"job");
    private CapabilityManifest tool(boolean self){return ConfiguredTool.create(OwnerSystem.TC,"own","본인 조회",ToolKind.BUSINESS,SchemaContracts.parse("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"),SchemaContracts.parse("{\"type\":\"object\"}"),List.of(),10000,self);}
    private ResourceResolver.CurrentAuthorization auth(OwnerSystem owner,String actor,String pdg,boolean valid){return new ResourceResolver.CurrentAuthorization(owner,tool(true).sourceAllowlistRef(),new ActorRef(actor),pdg,valid,Set.of(),Set.of("READ"));}
    @Test void emptyPermissionsAreVisibleOnlyForExplicitArgumentFreeSelfRead() {
        var self=tool(true);var ordinary=ConfiguredTool.create(OwnerSystem.TC,"ordinary","일반 조회",ToolKind.BUSINESS,self.inputSchema(),self.outputSchema(),List.of(),10000);
        var registry=new CapabilityRegistry(List.of(self,ordinary),Set.of(ImplementationPhase.PHASE_1),new ContractVersionPolicy());
        assertThat(registry.view(scope).capabilities()).containsExactly(self);
        assertThat(PlanValidator.authorized(self,auth(OwnerSystem.TC,"7",scope.pdg(),true),scope)).isTrue();
        assertThat(PlanValidator.authorized(ordinary,auth(OwnerSystem.TC,"7",scope.pdg(),true),scope)).isFalse();
    }
    @Test void verifiedOwnerActorDigestAndSessionAreStillRequired() {
        for(var authorization:List.of(auth(OwnerSystem.WM,"7",scope.pdg(),true),auth(OwnerSystem.TC,"8",scope.pdg(),true),auth(OwnerSystem.TC,"7","b".repeat(64),true),auth(OwnerSystem.TC,"7",scope.pdg(),false)))
            assertThat(PlanValidator.authorized(tool(true),authorization,scope)).isFalse();
        assertThat(PlanValidator.authorized(tool(true),null,scope)).isFalse();
    }
    @Test void sourceLookupRequiresExplicitSelfMappingAndCannotChangeActor() {
        var manifest=tool(true);
        assertThatThrownBy(()->new SourcePermissionMap.Entry(Set.of(),false)).isInstanceOf(IllegalArgumentException.class);
        var step=new SourceAuthorizationStep(new SourcePermissionMap(Map.of(manifest.sourceAllowlistRef(),new SourcePermissionMap.Entry(Set.of(),false,true))));
        assertThat(step.authorizeBefore(manifest.sourceAllowlistRef(),scope,new DelegatedCall("7","f".repeat(22)))).isInstanceOf(SourceAuthorizationStep.Granted.class);
        assertThat(step.authorizeBefore(manifest.sourceAllowlistRef(),scope,new DelegatedCall("8","f".repeat(22)))).isInstanceOf(SourceAuthorizationStep.Denied.class);
        assertThat(step.authorizeBefore("sources://TC/other",scope,new DelegatedCall("7","f".repeat(22)))).isInstanceOf(SourceAuthorizationStep.Denied.class);
    }
    @Test void selfReadCannotAcceptAUserArgumentOrBypassOrdinarySourceMappingJson() {
        var input=SchemaContracts.parse("{\"type\":\"object\",\"properties\":{\"subject\":{\"type\":\"string\"}},\"additionalProperties\":false}");
        assertThatThrownBy(()->ConfiguredTool.create(OwnerSystem.TC,"bad","본인",ToolKind.BUSINESS,input,tool(true).outputSchema(),List.of(),10000,true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->SourcePermissionMap.fromJson("{\"s\":{\"requiredPermCodes\":[],\"mockOnly\":false,\"authenticatedSelf\":true}}")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void snapshotRequiresServerBoundSelfIdentityForAnEmptyPermissionFact() {
        var rows=SchemaContracts.JSON.createArrayNode();var row=rows.addObject().put("number",1).put("sourceType","SYSTEM").put("bodyMasked","본인 권한").put("bodySha256",com.nori.ai.gateway.core.result.AnswerSnapshot.sha("본인 권한"));
        row.putArray("permissions");var location=row.putObject("location").put("toolId","own").put("ref","actor:7");
        var answer=SchemaContracts.JSON.createObjectNode().put("text","본문");
        assertThatThrownBy(()->new com.nori.ai.gateway.core.result.AnswerSnapshot("질문",answer,rows,"a".repeat(64))).isInstanceOf(IllegalArgumentException.class);
        location.put("accessScope","AUTHENTICATED_SELF").put("actorSubject","7");
        assertThatCode(()->new com.nori.ai.gateway.core.result.AnswerSnapshot("질문",answer,rows,"a".repeat(64))).doesNotThrowAnyException();
        location.put("actorSubject","8");
        assertThatThrownBy(()->new com.nori.ai.gateway.core.result.AnswerSnapshot("질문",answer,rows,"a".repeat(64))).isInstanceOf(IllegalArgumentException.class);
    }
}
