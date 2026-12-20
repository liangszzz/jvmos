package demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@SpringBootApplication
@RestController
public class Hello {
    @GetMapping("/hello")
    public String hello(@RequestParam(defaultValue = "jkern") String name) { return "hello " + name + "\n"; }

    public static void main(String[] args) { SpringApplication.run(Hello.class, args); }
}
