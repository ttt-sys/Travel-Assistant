package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.*;

import jakarta.validation.Valid;

import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 当前用户记忆及资源观测入口，身份仅从认证会话取得。 */
@RestController
@RequestMapping("/api/memory")
public class MemoryController {
    private final AuthService auth;
    private final TravelMemory memory;
    private final MemoryApplication application;
    private final ExecutionHooks hooks;

    public MemoryController(
            AuthService auth,
            TravelMemory memory,
            MemoryApplication application,
            ExecutionHooks hooks) {
        this.auth = auth;
        this.memory = memory;
        this.application = application;
        this.hooks = hooks;
    }

    @GetMapping
    public TravelMemory.Preference get(
            @RequestHeader(value = "Authorization", required = false) String token) {
        return memory.get(auth.actor(token));
    }

    @PutMapping
    public TravelMemory.Preference save(
            @RequestHeader(value = "Authorization", required = false) String token,
            @Valid @RequestBody TravelMemory.SaveInput input) {
        return memory.save(auth.actor(token), input);
    }

    /** 应用时读取最新偏好；只改当前草稿偏好字段，并记录普通手动变更，不创建申请。 */
    @PostMapping("/apply/{id}")
    public Conversation apply(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody VersionInput input) {
        return application.apply(auth.actor(token), id, input.version());
    }

    @GetMapping("/hooks")
    public List<ExecutionHooks.Record> hooks(
            @RequestHeader(value = "Authorization", required = false) String token) {
        return hooks.list(auth.actor(token));
    }
}
