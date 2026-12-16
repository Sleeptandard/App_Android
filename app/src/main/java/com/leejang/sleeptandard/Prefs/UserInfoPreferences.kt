package com.leejang.sleeptandard.Prefs

import android.content.Context
import androidx.core.content.edit
import com.leejang.sleeptandard.ClassFile.User

class UserInfoPreferences(private val context: Context) {

    private val prefs = context.getSharedPreferences("user_prefs", Context.MODE_PRIVATE)

    fun saveUserInfo(user: User){
        prefs.edit {
            putBoolean("isLogined", true)
            .putString("email", user.email)
                .putString("password", user.pw)
                .putString("nickname", user.nickname)
                .putString("gender", user.gender)
                .putString("birthdate", user.birthdate)
        }
    }

    fun loadUserInfo(): User{
        return User(
            email = prefs.getString("email", "") ?: "",
            pw = prefs.getString("password","") ?: "",
            nickname = loadNickname(),
            gender = prefs.getString("gender", "") ?: "",
            birthdate = prefs.getString("birthdate", "") ?: "",
        )
    }

    fun loadNickname(): String = prefs.getString("nickname", "").orEmpty()

    fun clearUserInfo(){
        prefs.edit {
            clear()
        }
    }

    fun isLogined(): Boolean{
        return prefs.getBoolean("isLogined", false)
    }
}
