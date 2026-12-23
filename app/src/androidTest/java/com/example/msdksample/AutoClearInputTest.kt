package com.example.msdksample

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.hasErrorText
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withSubstring
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AutoClearInputTest {
    @Test
    fun enteredDaysReachConfirmation() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.btnMenu)).perform(click())
            onView(withId(R.id.btnMenuTools)).perform(click())
            onView(withId(R.id.btnAutoClearApply)).perform(scrollTo(), click())

            onView(withId(R.id.etAutoClearDays)).perform(replaceText(""), typeText("0"), closeSoftKeyboard())
            onView(withText("下一步")).perform(click())
            onView(withId(R.id.etAutoClearDays)).check(matches(hasErrorText("请输入 1-365 之间的天数")))

            onView(withId(R.id.etAutoClearDays)).perform(replaceText(""), typeText("7"), closeSoftKeyboard())
            onView(withText("下一步")).perform(click())
            onView(withSubstring("每 7 天自动删除一次")).check(matches(isDisplayed()))
            onView(withText("取消")).perform(click())
        }
    }
}
