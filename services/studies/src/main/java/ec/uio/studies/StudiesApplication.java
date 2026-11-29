package ec.uio.studies;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class StudiesApplication {
    public static void main(String[] args) {
        SpringApplication.missingCiProbe();
        SpringApplication.run(StudiesApplication.class, args);
    }
}
