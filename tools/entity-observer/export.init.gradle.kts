import org.gradle.api.tasks.testing.Test

allprojects {
    tasks.withType<Test>().configureEach {
        providers.gradleProperty("entityObserverOutput").orNull?.let {
            systemProperty("entityObserverOutput", it)
        }
    }
}
