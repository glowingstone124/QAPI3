package org.qo;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.annotation.PostConstruct;
import org.qo.datas.DatabaseHealth;
import org.qo.datas.Nodes;
import org.qo.services.loginService.IPWhitelistServices;
import org.qo.services.loginService.Login;
import org.qo.services.loginService.LoginClientId;
import org.qo.services.loginService.RecentLoginService;
import org.qo.services.mmdb.Query;
import org.qo.services.proxyRelatedServices.ProxyRelatedImpl;
import org.qo.services.proxyRelatedServices.ProxyStatus;
import org.qo.services.registrationServices.RegistrationVerificationMethod;
import org.qo.services.registrationServices.RegistrationQuizProof;
import org.qo.services.registrationServices.RegistrationQuizService;
import org.qo.services.registrationServices.MinecraftRegistrationSessionService;
import org.qo.redis.Configuration;
import org.qo.services.messageServices.Msg;
import org.qo.services.gameStatusService.Status;
import org.qo.server.AvatarCache;
import org.qo.utils.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.CacheControl;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

import java.io.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.Date;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import static org.qo.utils.UserProcess.*;

@RestController
@SpringBootApplication
public class ApiApplication {
    //public static String status = "no old status found";
    public static int serverAlive;
    public static long PackTime;
    public static final ConcurrentHashMap<Integer, Integer> serverAliveMap = new ConcurrentHashMap<>();
    public static int requests = 0;
    private final UAUtil ua;
    private final ReturnInterface ri;
    private final ProxyRelatedImpl proxyRelatedImpl;
    private final Status status;
    public Login login;
    private UserProcess userProcess;
    public IPWhitelistServices ipWhitelistServices;
    private final Nodes nodes;
    private final RegistrationQuizService registrationQuizService;
    private final MinecraftRegistrationSessionService minecraftRegistrationSessionService;
    private final boolean chambersEnabled;
    private final RecentLoginService recentLoginService;
    private final DatabaseHealth databaseHealth;

    @Autowired
    public ApiApplication(UAUtil uaUtil, ReturnInterface ri, Status status, Login login, IPWhitelistServices ipWhitelistServices, ProxyRelatedImpl proxyRelatedImpl, UserProcess userProcess, Nodes nodes, RegistrationQuizService registrationQuizService, MinecraftRegistrationSessionService minecraftRegistrationSessionService, RecentLoginService recentLoginService, DatabaseHealth databaseHealth, @Value("${qapi.registration.chambers-enabled:false}") boolean chambersEnabled) {
        this.ri = ri;
        this.ua = uaUtil;
        this.status = status;
        this.login = login;
        this.ipWhitelistServices = ipWhitelistServices;
        this.userProcess = userProcess;
        this.proxyRelatedImpl = proxyRelatedImpl;
        this.nodes = nodes;
        this.registrationQuizService = registrationQuizService;
        this.minecraftRegistrationSessionService = minecraftRegistrationSessionService;
        this.chambersEnabled = chambersEnabled;
        this.recentLoginService = recentLoginService;
        this.databaseHealth = databaseHealth;
    }

    @PostConstruct
    public void init() {
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
        scheduler.scheduleAtFixedRate(this::reqCount, 0, 1, TimeUnit.SECONDS);
    }

    private void reqCount() {
        if (requests > 100) {
            System.out.println("Total " + requests + " in one sec");
        }
        requests = 0;
    }

    @RequestMapping("/attac")
    public void test() {
        requests++;
    }

    @RequestMapping("/")
    public ResponseEntity<String> root() {
        JsonObject returnObj = new JsonObject();
        returnObj.addProperty("code", 0);
        returnObj.addProperty("build", Funcs.version);
        returnObj.addProperty("online", status.countOnline() + " server(s)");
        returnObj.addProperty("sql", databaseHealth.isAvailable());
        returnObj.addProperty("redis", Configuration.INSTANCE.getEnableRedis());
        returnObj.addProperty("proxies", proxyRelatedImpl.getProxies(ProxyStatus.ALIVE).size());
        return ri.GeneralHttpHeader(returnObj.toString());
    }

    private int resolveServerIdAcceptingTa(String tokenHeader, String authHeader) {
        String token = AuthTokens.INSTANCE.resolve(tokenHeader, authHeader);
        if (token == null) return -1;
        int standardId = nodes.getServerFromToken(token);
        if (standardId >= 0) return standardId;
        Integer taId = nodes.getTaServerId(token);
        return taId != null ? taId : -1;
    }

    private Mono<Boolean> isTaRequestToken(String tokenHeader, String authHeader, String altTokenHeader) {
        String resolved = AuthTokens.INSTANCE.resolve(tokenHeader != null ? tokenHeader : altTokenHeader, authHeader);
        if (resolved == null) return Mono.just(false);
        if (nodes.isTaNodeToken(resolved)) return Mono.just(true);
        return userProcess.isTaSession(resolved).onErrorReturn(false);
    }

    @PostMapping("/qo/alive/upload")
    public ResponseEntity<Void> getAlive(
            @RequestBody String data,
            @RequestHeader(value = "Authorization", required = false) String header,
            @RequestHeader(value = "Token", required = false) String tokenHeader) {
        String resolvedToken = AuthTokens.INSTANCE.resolve(tokenHeader, header);
        int standardServerId = resolvedToken != null ? nodes.getServerFromToken(resolvedToken) : -1;
        int serverId = resolveServerIdAcceptingTa(tokenHeader, header);
        if (serverId < 0) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        JsonObject Heartbeat = JsonParser.parseString(data).getAsJsonObject();
        long packTime = Heartbeat.get("timestamp").getAsLong();
        long currentTime = new Date().getTime();
        int computedAlive;
        if (currentTime - packTime > 3000) {
            computedAlive = -1;
        } else {
            computedAlive = switch (Heartbeat.get("stat").getAsInt()) {
                case 0 -> 0;
                case 1 -> 1;
                default -> -1;
            };
        }
        serverAliveMap.put(serverId, computedAlive);
        if (standardServerId >= 0) {
            PackTime = packTime;
            serverAlive = computedAlive;
            if (computedAlive == 1) {
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                String uselessthings = sdf.format(new Date(PackTime));
                Logger.log("Server Stopped at " + PackTime, Logger.LogLevel.INFO);
                Msg.Companion.putSys("服务器停止于" + uselessthings);
            }
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/qo/alive/download")
    public String queryAlive(@RequestParam(required = false) Integer id) {
        JsonObject aliveJSON = new JsonObject();
        int stat = (id != null) ? serverAliveMap.getOrDefault(id, -1) : serverAlive;
        aliveJSON.addProperty("stat", stat);
        return aliveJSON.toString();
    }

    @PostMapping("/qo/upload/gametimerecord")
    public Mono<ResponseEntity<Void>> parser(
            @RequestParam(name = "name") String name,
            @RequestParam(name = "time") int time,
            @RequestHeader(value = "Token", required = false) String token,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        String resolved = AuthTokens.INSTANCE.resolve(token, authorization);
        if (resolved == null) return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
        int standardId = nodes.getServerFromToken(resolved);
        boolean isTaNode = standardId < 0 && nodes.getTaServerId(resolved) != null;
        if (standardId < 0 && !isTaNode) {
            return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
        }
        return userProcess.handleTime(name, time, isTaNode).thenReturn(ResponseEntity.noContent().build());
    }

    @GetMapping("/qo/download/getgametime")
    public Mono<ResponseEntity<String>> getTime(@RequestParam(name = "username") String username) {
        return userProcess.getTime(username).map(timeJson -> ri.GeneralHttpHeader(timeJson.toString()));
    }

    @GetMapping("/qo/download/logingreeting")
    public Mono<ResponseEntity<String>> loginGreeting(@RequestParam(name = "username") String username) {
        return userProcess.getTime(username)
                .map(timeJson -> ri.GeneralHttpHeader(ApiApplicationHelper.buildGreetingJson(timeJson, status).toString()));
    }

    @RequestMapping("/app/latest")
    public ResponseEntity<String> update() {
        JsonObject returnObj = new JsonObject();
        returnObj.addProperty("version", 9);
        returnObj.addProperty("die", false);
        return ri.GeneralHttpHeader(returnObj.toString());
    }

    @RequestMapping("/qo/time")
    public ResponseEntity<String> timedate() {
        long timeStamp = System.currentTimeMillis();
        return ri.success(String.valueOf(timeStamp));
    }

    @PostMapping("/qo/upload/status")
    public ResponseEntity<Void> handlePost(@RequestBody String data, @RequestHeader("Authorization") String header) {
        if (!status.upload(data, header)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok().build();
    }

    @PostMapping("/qo/online")
    public Mono<ResponseEntity<Void>> handleOnlineRequest(
            @RequestParam String name,
            @RequestParam(required = false, defaultValue = "") String ip,
            @RequestHeader(value = "Token", required = false) String token,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        if (resolveServerIdAcceptingTa(token, authorization) < 0) {
            return Mono.just(ResponseEntity.status(HttpStatus.UNAUTHORIZED).build());
        }
        return userProcess.recordPlayerOnline(name, ip)
                .thenReturn(ResponseEntity.noContent().build());
    }

    @PostMapping("/qo/offline")
    public ResponseEntity<Void> handleOffRequest(
            @RequestParam String name,
            @RequestHeader(value = "Token", required = false) String token,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        if (resolveServerIdAcceptingTa(token, authorization) < 0) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        handlePlayerOffline(name);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/qo/download/stats")
    public ResponseEntity<String> getServerStatistic() throws IOException {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new ResponseEntity<>(getServerStats(), headers, HttpStatus.OK);
    }

    @GetMapping("/qo/download/statpic")
    public ResponseEntity<Resource> handleStat() throws Exception {
        byte[] bar = Files.readAllBytes(Path.of("output.png"));
        Resource imageResource = new ByteArrayResource(bar);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.IMAGE_PNG);
        return new ResponseEntity<>(imageResource, headers, HttpStatus.OK);
    }

    @GetMapping(value = "/qo/download/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<String>> returnStatus(@RequestParam(required = false) Integer id) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        int statusId = (id == null) ? 1 : id;

        return status.downloadReactive(statusId)
                .map(statusJson -> new ResponseEntity<>(statusJson.toString(), headers, HttpStatus.OK));
    }

    @GetMapping(value = "/qo/download/status", headers = "Accept=text/event-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Flux<ServerSentEvent<String>>> streamStatusSse(
            @RequestParam(required = false) Integer id,
            @RequestParam(required = false) String event) {
        int statusId = (id == null) ? 1 : id;
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl(CacheControl.noCache().noTransform());
        headers.add("X-Accel-Buffering", "no");

        return ResponseEntity.ok()
                .headers(headers)
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(status.streamStatusFlux(statusId, event));
    }

    @GetMapping(value = {"/qo/download/status/stream", "/qo/stream/status"})
    public ResponseEntity<Flux<ServerSentEvent<String>>> streamStatusExplicit(
            @RequestParam(required = false) Integer id,
            @RequestParam(required = false) String event) {
        int statusId = (id == null) ? 1 : id;
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl(CacheControl.noCache().noTransform());
        headers.add("X-Accel-Buffering", "no");

        return ResponseEntity.ok()
                .headers(headers)
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(status.streamStatusFlux(statusId, event));
    }

    /**
     * Inserts user data into the system.
     *
     * @param name     The name of the user. This parameter is required.
     * @param uid      The unique identifier for the user. This parameter is required.
     * @param password The password for the user. This parameter is required.
     * @param request  The HTTP servlet request. This is used to determine request details such as user agent.
     * @return A ResponseEntity containing a JSON response. If the request is identified as coming from a CLI tool,
     * the response will indicate failure with a HTTP status of BAD_REQUEST. Otherwise, the response will be processed
     * by the UserProcess.regMinecraftUser method.
     * @throws Exception If an error occurs during the processing of the user data.
     */
    @PostMapping(value = "/qo/upload/registry", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<String>> InsertData(@RequestBody RegisterRequest registration, ServerHttpRequest request) {
        if (ua.isCLIToolRequest(request)) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            return Mono.just(new ResponseEntity<>("failed", headers, HttpStatus.BAD_REQUEST));
        }
        return ApiApplicationHelper.handleRegistration(registration, request, chambersEnabled, minecraftRegistrationSessionService, registrationQuizService, userProcess, ri);
    }

    public record RegisterRequest(String name, Long uid, String password, String verificationMethod, String verificationToken) {}

    @PostMapping(value = "/qo/upload/confirmation", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<String>> verifyReg(@RequestBody ConfirmationRequest confirmation,
                                            @RequestHeader("Authorization") String authorization) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        String nodeToken = AuthTokens.INSTANCE.resolve(null, authorization);
        if (nodeToken == null || nodes.getServerFromToken(nodeToken) != 0) {
            JsonObject statObj = new JsonObject();
            statObj.addProperty("result", false);
            return Mono.just(new ResponseEntity<>(statObj.toString(), headers, HttpStatus.UNAUTHORIZED));
        }
        Mono<Boolean> verification = switch (confirmation.task()) {
            case 0 -> userProcess.validateMinecraftUser(confirmation.token(), confirmation.uid());
            case 1 -> userProcess.validatePasswordUpdateRequest(confirmation.token(), confirmation.uid());
            default -> Mono.just(false);
        };
        return verification.map(result -> {
            JsonObject response = new JsonObject();
            response.addProperty("result", result);
            return new ResponseEntity<>(response.toString(), headers, HttpStatus.OK);
        });
    }

    public record ConfirmationRequest(String token, Long uid, int task) {}

    @PostMapping(value = "/qo/upload/password", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<String>> requestUpdatePassword(@RequestBody PasswordResetRequest reset) {
        return userProcess.updatePassword(reset.uid(), reset.password());
    }

    public record PasswordResetRequest(Long uid, String password) {}

    public Mono<ResponseEntity<String>> avartarTrans(String name) {
        return avatarResponse(name, null);
    }

    @RequestMapping("/qo/download/avatar")
    public Mono<ResponseEntity<String>> avartarTrans(@RequestParam() String name, ServerHttpRequest request) {
        return avatarResponse(name, avatarPublicBaseUrl(request));
    }

    static String avatarPublicBaseUrl(ServerHttpRequest request) {
        return ApiApplicationHelper.avatarPublicBaseUrl(request);
    }

    private Mono<ResponseEntity<String>> avatarResponse(String name, String publicBaseUrl) {
        if (name == null || name.isEmpty()) {
            return Mono.just(ri.GeneralHttpHeader("no input", HttpStatus.BAD_REQUEST));
        }
        if (!AvatarCache.isValidName(name)) {
            return Mono.just(ri.GeneralHttpHeader("invalid Minecraft username", HttpStatus.BAD_REQUEST));
        }
        return userProcess.avatarTrans(name, publicBaseUrl).map(ri::GeneralHttpHeader);
    }

    // Do not constrain content negotiation here.  The response always sets
    // image/png explicitly, while accepting a broad request Accept header
    // keeps image elements and API clients from receiving a 406 response.
    @GetMapping("/qo/download/avatar/image")
    public Mono<ResponseEntity<byte[]>> avatarImage(
            @RequestParam(required = false) String name,
            @RequestParam(required = false) String key) {
        if (key == null && !AvatarCache.isValidName(name)) {
            return Mono.just(ResponseEntity.badRequest().build());
        }
        if (key != null && !AvatarCache.isValidCacheKey(key)) {
            return Mono.just(ResponseEntity.badRequest().build());
        }
        return Mono.fromCallable(() -> key == null ? AvatarCache.read(name) : AvatarCache.readKey(key))
                .subscribeOn(Schedulers.boundedElastic())
                .map(bytes -> {
                    if (bytes == null) {
                        return ResponseEntity.notFound().build();
                    }
                    HttpHeaders headers = new HttpHeaders();
                    headers.setContentType(MediaType.IMAGE_PNG);
                    headers.setCacheControl(CacheControl
                            .maxAge(1, TimeUnit.DAYS)
                            .cachePublic());
                    return new ResponseEntity<>(bytes, headers, HttpStatus.OK);
                });
    }

    private ResponseEntity<String> taForbiddenResponse() {
        return ri.GeneralHttpHeader(
                org.qo.services.taServices.TaRestrictionWebFilter.TA_FORBIDDEN_BODY,
                HttpStatus.FORBIDDEN
        );
    }

    @RequestMapping("/qo/download/registry")
    public Mono<ResponseEntity<String>> GetData(
            @RequestParam String name,
            @RequestHeader(value = "Token", required = false) String nodeToken,
            @RequestHeader(value = "token", required = false) String userToken,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return isTaRequestToken(userToken, authorization, nodeToken)
                .flatMap(restricted -> restricted
                        ? Mono.just(taForbiddenResponse())
                        : userProcess.queryReg(name).map(ri::GeneralHttpHeader));
    }

    @GetMapping("/qo/kotshi/player")
    public Mono<ResponseEntity<String>> queryKotshiPlayer(
            @RequestParam String name,
            @RequestHeader(value = "Token", required = false) String nodeToken,
            @RequestHeader(value = "token", required = false) String userToken,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        return isTaRequestToken(userToken, authorization, nodeToken)
                .flatMap(restricted -> restricted
                        ? Mono.just(taForbiddenResponse())
                        : userProcess.queryKotshiReg(name));
    }

    @GetMapping("/qo/webmsg/download")
    public ResponseEntity<String> returnWeb(@RequestHeader("Authorization") String authorization) {
        String token = AuthTokens.INSTANCE.resolve(null, authorization);
        if (token == null || nodes.getServerFromToken(token) < 0) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("{\"code\":401}");
        }
        return ri.GeneralHttpHeader(Msg.Companion.webGet());
    }

    @GetMapping("/qo/download/name")
    public Mono<ResponseEntity<String>> queryPlayerName(
            @RequestParam long qq,
            @RequestHeader(value = "Token", required = false) String nodeToken,
            @RequestHeader(value = "token", required = false) String userToken,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return isTaRequestToken(userToken, authorization, nodeToken)
                .flatMap(restricted -> restricted
                        ? Mono.just(taForbiddenResponse())
                        : userProcess.queryReg(qq).map(body -> new ResponseEntity<>(body, headers, HttpStatus.OK)));
    }

    @GetMapping("/qo/download/ip")
    public ResponseEntity<String> queryIp(@RequestParam String ip) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new ResponseEntity<>((String.valueOf(Query.INSTANCE.isCN(ip))), headers, HttpStatus.OK);
    }

    @GetMapping("/qo/download/ip/whitelisted")
    public Mono<ResponseEntity<String>> queryIpWhitelist(@RequestParam String ip) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return ipWhitelistServices.whitelistedWrapperReactive(ip)
                .map(body -> new ResponseEntity<>(body, headers, HttpStatus.OK));
    }

    @PostMapping(value = "/qo/game/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<String>> login(@RequestBody LoginRequest credentials, ServerHttpRequest request) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (ua.isCLIToolRequest(request)) return Mono.just(new ResponseEntity<>("failed", headers, HttpStatus.BAD_REQUEST));
        if (credentials.username() == null || credentials.password() == null || credentials.password().length() > 128) {
            return Mono.just(new ResponseEntity<>("{\"result\":false}", headers, HttpStatus.BAD_REQUEST));
        }
        LoginClientId clientId = LoginClientId.from(credentials.clientId());
        if (clientId == null || clientId == LoginClientId.QMOD || clientId == LoginClientId.ORIN) {
            return Mono.just(new ResponseEntity<>("{\"result\":false,\"code\":\"INVALID_CLIENT_ID\"}", headers, HttpStatus.BAD_REQUEST));
        }
        return userProcess.performLogin(credentials.username(), credentials.password(), credentials.ip(), Boolean.TRUE.equals(credentials.web()), clientId)
                .flatMap(result -> {
                    if (!result.getFirst()) {
                        JsonObject retObj = new JsonObject();
                        retObj.addProperty("result", false);
                        retObj.addProperty("token", (String) null);
                        retObj.addProperty("clientId", clientId.getId());
                        return Mono.just(new ResponseEntity<>(retObj.toString(), headers, HttpStatus.OK));
                    }
                    if (!Boolean.TRUE.equals(credentials.web())) {
                        recentLoginService.recordSuccessfulLogin(credentials.username(), credentials.ip());
                    }
                    return userProcess.isTaUser(credentials.username())
                            .onErrorReturn(false)
                            .map(isTa -> {
                                JsonObject retObj = new JsonObject();
                                retObj.addProperty("result", true);
                                retObj.addProperty("token", result.getSecond());
                                retObj.addProperty("clientId", clientId.getId());
                                retObj.addProperty("account_type", Boolean.TRUE.equals(isTa) ? "ta" : "qo");
                                retObj.addProperty("temp", Boolean.TRUE.equals(isTa));
                                return new ResponseEntity<>(retObj.toString(), headers, HttpStatus.OK);
                            });
                });
    }

    public record LoginRequest(String username, String password, String ip, Boolean web, String clientId) {}

    @PostMapping("/qo/upload/loginattempt")
    public Mono<Void> handleLoginAttemptLogging(@RequestBody String data, @RequestParam(name = "auth", required = true) String auth) throws Exception {
        Funcs fc = new Funcs();
        if (fc.verify(auth, Funcs.Perms.FULL)) {
            return login.insertLoginLogReactive(data);
        }
        return Mono.empty();
    }

    @PostMapping("/qo/upload/explevel")
    public Mono<Void> handleExpLevelUpdate(@RequestParam String token, @RequestParam int lvl, @RequestParam String username) {
        if (nodes.getServerFromToken(token) != 1) {
            return Mono.empty();
        }

        return userProcess.updateLevel(username, lvl);
    }
}
