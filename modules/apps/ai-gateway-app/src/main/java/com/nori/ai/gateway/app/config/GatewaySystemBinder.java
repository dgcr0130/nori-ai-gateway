package com.nori.ai.gateway.app.config;

import com.nori.ai.gateway.core.llm.ClassificationIntent;
import java.util.Arrays;
import org.springframework.boot.context.properties.bind.*;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.core.env.Environment;

/** 순수 core 레코드의 호환 생성자가 Spring 설정 생성자 선택에 영향을 주지 않게 합니다. */
final class GatewaySystemBinder {
    private GatewaySystemBinder(){}
    static Binder create(Environment environment){
        BindConstructorProvider constructors=(target,nested)->{
            if(target.getType().resolve()!=ClassificationIntent.class)return BindConstructorProvider.DEFAULT.getBindConstructor(target,nested);
            try{return ClassificationIntent.class.getDeclaredConstructor(Arrays.stream(ClassificationIntent.class.getRecordComponents()).map(java.lang.reflect.RecordComponent::getType).toArray(Class<?>[]::new));}
            catch(NoSuchMethodException invalid){throw new IllegalStateException("의도 설정 정본 생성자를 찾을 수 없습니다",invalid);}
        };
        return new Binder(ConfigurationPropertySources.get(environment),new PropertySourcesPlaceholdersResolver(environment),ApplicationConversionService.getSharedInstance(),null,null,constructors);
    }
}
