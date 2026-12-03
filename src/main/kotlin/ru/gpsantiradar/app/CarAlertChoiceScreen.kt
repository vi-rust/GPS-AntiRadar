package ru.gpsantiradar.app

import android.content.Context
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template

class CarAlertChoiceScreen(carContext: CarContext, private val type: Int? = null) : Screen(carContext) {
    override fun onGetTemplate(): Template {
        val settings = AlertAudioSettings(carContext.getSharedPreferences(AppSettings.PREFERENCES, Context.MODE_PRIVATE))
        val items = ItemList.Builder()
        fun choice(title: String, selected: Boolean, save: () -> Unit) {
            val row = Row.Builder().setTitle(title).setOnClickListener {
                save()
                finish()
            }
            if (selected) row.addText("Выбрано")
            items.addItem(row.build())
        }
        if (type == null) {
            for (profile in AlertProfile.entries) {
                choice(profile.title, profile == settings.profile) { settings.profile = profile }
            }
        } else {
            for (sound in AlertSound.entries) {
                choice(sound.title, sound == settings.customSound(type)) { settings.setCustomSound(type, sound) }
            }
        }
        return ListTemplate.Builder().setTitle(type?.let(RadarBaseTypes::name) ?: "Профиль оповещений")
            .setHeaderAction(Action.BACK).setSingleList(items.build()).build()
    }
}

class CarAlertTypesScreen(carContext: CarContext) : Screen(carContext) {
    private val types = RadarBaseTypes.typesByName()
    private var page = 0

    override fun onGetTemplate(): Template {
        val settings = AlertAudioSettings(carContext.getSharedPreferences(AppSettings.PREFERENCES, Context.MODE_PRIVATE))
        val limit = carContext.getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        val pageSize = (limit - 2).coerceAtLeast(1)
        page = page.coerceAtMost(types.lastIndex / pageSize)
        val start = page * pageSize
        val end = minOf(start + pageSize, types.size)
        val items = ItemList.Builder()
        fun pageRow(title: String, delta: Int) = Row.Builder().setTitle(title).setOnClickListener {
            page += delta
            invalidate()
        }.build()
        if (page > 0) items.addItem(pageRow("Предыдущая страница", -1))
        for (index in start until end) {
            val type = types[index]
            items.addItem(Row.Builder().setTitle(RadarBaseTypes.name(type)).addText(settings.customSound(type).title)
                .setBrowsable(true).setOnClickListener { screenManager.push(CarAlertChoiceScreen(carContext, type)) }.build())
        }
        if (end < types.size) items.addItem(pageRow("Следующая страница", 1))
        return ListTemplate.Builder().setTitle("Настройки профиля").setHeaderAction(Action.BACK)
            .setSingleList(items.build()).build()
    }
}
