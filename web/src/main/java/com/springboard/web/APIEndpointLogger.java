package com.springboard.web;

import com.google.common.collect.Lists;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.Collections;
import java.util.List;
import java.util.Set;

@Slf4j
public class APIEndpointLogger {

    @EventListener
    public void logEndpoints(ContextRefreshedEvent event) {
        ApplicationContext applicationContext = event.getApplicationContext();
        RequestMappingHandlerMapping requestMappingHandlerMapping = applicationContext.getBean(
                "requestMappingHandlerMapping", RequestMappingHandlerMapping.class);

        List<String> endpoints = Lists.newArrayList();

        requestMappingHandlerMapping.getHandlerMethods().keySet().forEach(key -> {
            if (!key.getMethodsCondition().isEmpty()) {
                endpoints.add(getAPIEndpoint(key));
            }
        });

        Collections.sort(endpoints);

        endpoints.forEach(endpoint -> log.info("Registering {} ", endpoint));
    }

    private String getAPIEndpoint(RequestMappingInfo key) {
        StringBuilder builder = new StringBuilder();

        Set<RequestMethod> httpMethods = key.getMethodsCondition().getMethods();
        builder.append(httpMethods.size() == 1 ? httpMethods.iterator().next() : httpMethods);

        builder.append(' ').append(key.getActivePatternsCondition());

        return builder.toString();
    }
}
