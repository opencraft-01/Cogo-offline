/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.itsaky.androidide.actions.main

import android.content.Context
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import com.itsaky.androidide.R
import com.itsaky.androidide.actions.ActionData
import com.itsaky.androidide.actions.ActionItem
import com.itsaky.androidide.actions.markInvisible
import com.itsaky.androidide.activities.MainActivity
import com.itsaky.androidide.idetooltips.TooltipTag

/**
 * "Open a project from ZIP" on the main screen: pick a `.zip` archive and import the project
 * inside it into the projects directory, then open it.
 */
class OpenZipProjectAction(
	context: Context,
) : ActionItem {
	override val id: String = ID

	companion object {
		const val ID = "ide.main.openZipProject"
	}

	override var label: String = context.getString(R.string.open_zip_project)
	override var visible: Boolean = true
	override var enabled: Boolean = true
	override var icon: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_zip_project)
	override var requiresUIThread: Boolean = true
	override var location: ActionItem.Location = ActionItem.Location.MAIN_SCREEN

	/** Right after "Open a saved project", which it is a sibling of. */
	override val order: Int = 2

	override fun retrieveTooltipTag(isReadOnlyContext: Boolean): String = TooltipTag.PROJECT_OPEN

	override fun prepare(data: ActionData) {
		super.prepare(data)
		val context = data.get(Context::class.java)
		if (context !is MainActivity) {
			markInvisible()
		}
	}

	override suspend fun execAction(data: ActionData): Any {
		val context = data.get(Context::class.java) as? MainActivity ?: return false
		return context.showOpenZipProject()
	}
}
