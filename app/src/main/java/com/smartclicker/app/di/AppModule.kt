package com.smartclicker.app.di

import android.content.Context
import androidx.room.Room
import com.smartclicker.app.data.db.AppDatabase
import com.smartclicker.app.data.db.ScriptDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.serialization.json.Json

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides @Singleton
    fun database(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "smartclicker.db").build()

    @Provides
    fun scriptDao(db: AppDatabase): ScriptDao = db.scriptDao()

    @Provides @Singleton
    fun json(): Json = Json { ignoreUnknownKeys = true }
}
