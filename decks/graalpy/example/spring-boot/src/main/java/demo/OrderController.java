package demo;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
public class OrderController {
    private final PythonLogic python;

    public OrderController(PythonLogic python) { this.python = python; }

    @GetMapping("/ping")
    public String ping() { return "pong"; }   // pure Java baseline

    @PostMapping(value = "/quote", produces = MediaType.APPLICATION_JSON_VALUE)
    public String quote(@RequestBody String order) { return python.call("quote", order); }

    @PostMapping(value = "/report", produces = MediaType.APPLICATION_JSON_VALUE)
    public String report(@RequestBody String orders) { return python.call("report", orders); }
}
