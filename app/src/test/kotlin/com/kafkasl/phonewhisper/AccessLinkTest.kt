package com.kafkasl.phonewhisper

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** An access link opens the app, which also asks the server what is left at the same moment. */
class AccessLinkTest {
    private val app = FakeContext()
    private val server = MockWebServer()
    private val oldServer = FreeMinutes.server
    private val asked = CountDownLatch(1)
    private val answer = CountDownLatch(1)

    @Before fun setUp() {
        // Knows GOOD. Any other request is held until [answer], and told it has no given hours.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val access = if (request.headers["X-Access-Code"] == GOOD) """{"who":"A","seconds":null,"used_seconds":0}""" else {
                    asked.countDown()
                    answer.await(10, TimeUnit.SECONDS)
                    "null"
                }
                return MockResponse.Builder().body("""{"used_seconds":0,"free_seconds":1800,"access":$access}""").build()
            }
        }
        server.start()
        FreeMinutes.server = server.url("/").toString().trimEnd('/')
    }

    @After fun tearDown() {
        answer.countDown()
        FreeMinutes.server = oldServer
        server.close()
    }

    private fun tapLink(code: String): Access.Answer {
        val done = ArrayBlockingQueue<Access.Answer>(1)
        Access.useCode(app, code) { done.put(it) }
        return done.poll(10, TimeUnit.SECONDS)!!
    }

    private fun linkDuringAnEarlierRequest() {
        val earlier = thread { FreeMinutes.usageNow(app) }
        assertTrue(asked.await(10, TimeUnit.SECONDS))
        assertNull(tapLink(GOOD).error)
        answer.countDown()
        earlier.join(10_000)
        assertEquals("the app said the hours are ready", GOOD, Access.code(app))
    }

    @Test fun anAnswerFromBeforeTheLinkKeepsItsCode() = linkDuringAnEarlierRequest()

    @Test fun anAnswerAboutAnOlderCodeKeepsTheNewOne() {
        app.getSharedPreferences("phonewhisper", 0).edit().putString("access_code", OLD).apply()
        linkDuringAnEarlierRequest()
    }

    @Test fun aRemovedCodeIsStillForgotten() {
        app.getSharedPreferences("phonewhisper", 0).edit().putString("access_code", OLD).apply()
        answer.countDown()
        FreeMinutes.usageNow(app)
        assertNull(Access.code(app))
    }

    private companion object {
        const val GOOD = "AAAABBBBCCCC"
        const val OLD = "DDDDEEEEFFFF"
    }
}
