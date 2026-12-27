package seatlock;

import java.time.Duration;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.*;

@Configuration(proxyBeanMethods=false)
class StaticAssets implements WebMvcConfigurer {
    @Override public void addResourceHandlers(ResourceHandlerRegistry resources) {
        resources.addResourceHandler("/assets/**")
            .addResourceLocations("classpath:/static/assets/")
            .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
        resources.addResourceHandler("/*.jpg")
            .addResourceLocations("classpath:/static/")
            .setCacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePublic());
    }
}
