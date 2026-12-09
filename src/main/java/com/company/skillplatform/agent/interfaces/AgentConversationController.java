package com.company.skillplatform.agent.interfaces;
import com.company.skillplatform.agent.application.AgentConversationService;
import com.company.skillplatform.agent.application.AgentBatchDownloadService;
import com.company.skillplatform.bundle.application.BundleService;
import jakarta.validation.Valid;import jakarta.validation.constraints.*;import java.util.*;
import org.springframework.http.*;import org.springframework.security.access.prepost.PreAuthorize;import org.springframework.security.core.Authentication;import org.springframework.web.bind.annotation.*;import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
@RestController @RequestMapping("/api/v1/agent") @PreAuthorize("hasAuthority('skill:browse')")
public class AgentConversationController{
 private final AgentConversationService service;private final AgentBatchDownloadService batchDownloads;public AgentConversationController(AgentConversationService service,AgentBatchDownloadService batchDownloads){this.service=service;this.batchDownloads=batchDownloads;}
 @org.springframework.beans.factory.annotation.Autowired private com.company.skillplatform.agent.application.AgentResourceDelivery resources;
 @GetMapping("/runs/{key}/resource-access/{item}")
 @ResponseStatus(HttpStatus.NO_CONTENT)
 void resourceAccess(@PathVariable String key,@PathVariable String item,Authentication auth) {
  resources.assertResourceAccess(key,item,(Long)auth.getPrincipal());
 }
 @GetMapping("/runs/{key}/resource-downloads/{item}")
 ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> download(
         @PathVariable String key,@PathVariable String item,Authentication auth) {
  var file=resources.download(key,item,(Long)auth.getPrincipal());
  return ResponseEntity.ok().contentType(MediaType.parseMediaType(file.contentType())).cacheControl(CacheControl.noStore())
          .header(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment()
                  .filename(file.filename(),java.nio.charset.StandardCharsets.UTF_8).build().toString())
          .body(output->{try(var stream=file.stream().get()){stream.transferTo(output);}});
 }
 @PostMapping("/runs/{key}/wiki-downloads")
 ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> downloadWikis(
         @PathVariable String key,@Valid @RequestBody WikiDownloadRequest request,Authentication auth) {
  var files=resources.wikiDownloads(key,request.itemIds(),(Long)auth.getPrincipal());
  return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip")).cacheControl(CacheControl.noStore())
          .header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename=wiki-documents.zip")
          .body(output->{
           try(var zip=new java.util.zip.ZipOutputStream(output,java.nio.charset.StandardCharsets.UTF_8)){
            int index=0;
            for(var file:files){
             String filename=file.filename().replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_");
             zip.putNextEntry(new java.util.zip.ZipEntry(++index+"-"+filename));
             try(var stream=file.stream().get()){stream.transferTo(zip);}
             zip.closeEntry();
            }
           }
          });
 }
 public record WikiDownloadRequest(@NotEmpty @Size(max=20) List<@NotBlank @Size(max=64) String> itemIds){}
 @GetMapping("/profiles")List<AgentConversationService.ProfileView>profiles(){return service.profiles();}
 @PostMapping("/sessions")AgentConversationService.SessionView create(@Valid@RequestBody CreateSession r,Authentication a){return service.create((Long)a.getPrincipal(),r.profileKey,r.context==null?null:r.context.platform,r.context==null?null:r.context.osType);}
 @GetMapping("/sessions")List<AgentConversationService.SessionSummary>list(Authentication a){return service.list((Long)a.getPrincipal());}
 @GetMapping("/sessions/{key}")AgentConversationService.SessionView get(@PathVariable String key,Authentication a){return service.get(key,(Long)a.getPrincipal());}
 @DeleteMapping("/sessions/{key}")@ResponseStatus(HttpStatus.NO_CONTENT)void close(@PathVariable String key,Authentication a){service.close(key,(Long)a.getPrincipal());}
 @PatchMapping("/sessions/{key}/context")AgentConversationService.SessionView updateContext(@PathVariable String key,@Valid@RequestBody Context r,Authentication a){return service.updateContext(key,(Long)a.getPrincipal(),r.platform,r.osType);}
 @PostMapping("/sessions/{key}/messages")ResponseEntity<AgentConversationService.AcceptedRun>send(@PathVariable String key,@Valid@RequestBody SendMessage r,Authentication a){return ResponseEntity.accepted().body(service.send(key,(Long)a.getPrincipal(),r.content,r.context==null?null:r.context.platform,r.context==null?null:r.context.osType,r.context!=null));}
 @GetMapping("/runs/{key}/catalogs/{catalogId}") Object catalog(@PathVariable String key,@PathVariable String catalogId,@RequestParam(defaultValue="0") int page,Authentication a){return service.catalog(key,(Long)a.getPrincipal(),catalogId,page);}
 @PostMapping("/runs/{key}/catalog-bundles") BundleService.BundleView catalogBundle(@PathVariable String key,@Valid @RequestBody CatalogBundleRequest request,Authentication a){
  return batchDownloads.createCatalogBundle(key,(Long)a.getPrincipal(),request.catalogId(),request.platform(),request.osType(),request.skillIds(),request.all(),request.expectedTotal());
 }
 public record CatalogBundleRequest(@NotBlank String catalogId,String platform,String osType,@Size(max=500) List<@Positive Long> skillIds,boolean all,Long expectedTotal){}
 @PostMapping("/runs/{key}/bundle")BundleService.BundleView bundle(@PathVariable String key,@Valid@RequestBody BatchRequest r,Authentication a){return batchDownloads.create(key,(Long)a.getPrincipal(),r.platform,r.osType,r.skillKeys);}
 @GetMapping(value="/runs/{key}/events",produces=MediaType.TEXT_EVENT_STREAM_VALUE)SseEmitter events(@PathVariable String key,@RequestHeader(value="Last-Event-ID",required=false)String last,Authentication a){return service.subscribe(key,(Long)a.getPrincipal(),lastEventId(last));}
 @GetMapping("/runs/{key}")AgentConversationService.RunView run(@PathVariable String key,Authentication a){return service.run(key,(Long)a.getPrincipal());}
 @PostMapping("/runs/{key}:cancel")@ResponseStatus(HttpStatus.ACCEPTED)void cancel(@PathVariable String key,Authentication a){service.cancel(key,(Long)a.getPrincipal());}
 public record Context(String platform,String osType){} public record CreateSession(@NotBlank String profileKey,Context context){} public record SendMessage(@NotBlank@Size(max=10000)String content,Context context){}
 public record BatchRequest(@NotBlank String platform,@NotBlank String osType,@Size(max=40)List<@NotBlank String>skillKeys){}
 private long lastEventId(String value){if(value==null||value.isBlank())return 0;try{return Math.max(0,Long.parseLong(value));}catch(NumberFormatException ignored){return 0;}}
}
