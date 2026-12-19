package io.github.motomeri.yuukabot.host

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class YuukaBotApplication

fun main(args: Array<String>) {
    runApplication<YuukaBotApplication>(*args)
}
