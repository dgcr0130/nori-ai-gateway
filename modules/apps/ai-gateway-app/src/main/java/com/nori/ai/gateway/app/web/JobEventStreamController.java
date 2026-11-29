package com.nori.ai.gateway.app.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

@RestController
public final class JobEventStreamController {
    private final ResultResponseAssembler responses;private final SseHub hub;
    public JobEventStreamController(ResultResponseAssembler responses,SseHub hub) {this.responses=responses;this.hub=hub;}
    @GetMapping(value="/v1/analyses/{jobId}/events",produces="text/event-stream")
    public void events(HttpServletRequest request,HttpServletResponse response,@PathVariable String jobId,@RequestHeader(value="Last-Event-ID",required=false)String lastEventId)throws java.io.IOException {
        var scope=ApiRequestInput.scope(request);var access=responses.assemble(scope,jobId);responses.assertLive(access);
        hub.connect(scope,jobId,lastEventId,request,response);
    }
}
