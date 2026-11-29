package com.nori.ai.gateway.core.feedback;

import com.nori.ai.gateway.core.scope.VerifiedSystemScope;
import java.util.Map;

@FunctionalInterface
public interface ReviewedGlossary {
    record Binding(long version,Map<String,String> glossary){public Binding{glossary=Map.copyOf(glossary);}}
    Map<String,String> current(VerifiedSystemScope scope,Map<String,String> initial);
    default Binding bind(VerifiedSystemScope scope,Map<String,String> initial){return new Binding(0,current(scope,initial));}
    default void ensureReady(VerifiedSystemScope scope){}
    default void confirmReady(VerifiedSystemScope scope){}
}
