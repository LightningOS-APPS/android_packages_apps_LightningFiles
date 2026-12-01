/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.fileproperties

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.forEach
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.viewbinding.ViewBinding
import com.lightning.files.R
import com.lightning.files.compat.foregroundCompat
import com.lightning.files.compat.getDrawableCompat
import com.lightning.files.databinding.FilePropertiesTabFragmentBinding
import com.lightning.files.databinding.FilePropertiesTabItemBinding
import com.lightning.files.util.Failure
import com.lightning.files.util.Loading
import com.lightning.files.util.Stateful
import com.lightning.files.util.fadeToVisibilityUnsafe
import com.lightning.files.util.layoutInflater
import com.lightning.files.util.performTickHaptic
import com.lightning.files.util.showToast

abstract class FilePropertiesTabFragment : Fragment() {
    protected lateinit var binding: FilePropertiesTabFragmentBinding

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        FilePropertiesTabFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        binding.swipeRefreshLayout.setOnRefreshListener { refresh() }
    }

    abstract fun refresh()

    protected inline fun <T> bindView(stateful: Stateful<T>, block: ViewBuilder.(T) -> Unit) {
        val value = stateful.value
        val hasValue = value != null
        binding.progress.fadeToVisibilityUnsafe(stateful is Loading && !hasValue)
        binding.swipeRefreshLayout.isRefreshing = stateful is Loading && hasValue
        binding.errorText.fadeToVisibilityUnsafe(stateful is Failure && !hasValue)
        if (stateful is Failure) {
            stateful.throwable.printStackTrace()
            val error = stateful.throwable.toString()
            if (hasValue) {
                showToast(error)
            } else {
                binding.errorText.text = error
            }
        }
        binding.scrollView.fadeToVisibilityUnsafe(hasValue)
        if (value != null) {
            ViewBuilder(binding.linearLayout).apply {
                block(value)
                build()
            }
        }
    }

    protected class ViewBuilder(val linearLayout: LinearLayout) {
        private val scrapViews = mutableMapOf<Class<out ViewBinding>, MutableList<ViewBinding>>()

        init {
            linearLayout.forEach { view ->
                val binding = view.tag as ViewBinding
                scrapViews.getOrPut(binding.javaClass) { mutableListOf() } += binding
            }
            linearLayout.removeAllViews()
        }

        @Suppress("UNCHECKED_CAST")
        fun <T : ViewBinding> getScrapItemBinding(bindingClass: Class<T>): T? =
            scrapViews[bindingClass]?.removeLastOrNull() as T?

        fun addView(binding: ViewBinding) {
            linearLayout.addView(binding.root)
        }

        fun addItemView(
            hint: String,
            text: String,
            onClickListener: ((View) -> Unit)? = null
        ): TextView {
            val itemBinding =
                getScrapItemBinding(FilePropertiesTabItemBinding::class.java)?.also { addView(it) }
                    ?: FilePropertiesTabItemBinding.inflate(
                        linearLayout.context.layoutInflater, linearLayout, true
                    )
                        .also { it.root.tag = it }
            val isClickable = onClickListener != null
            itemBinding.hintText.text = hint
            itemBinding.text.text = text
            itemBinding.actionBadge.isVisible = isClickable
            itemBinding.text.setTextIsSelectable(!isClickable)
            if (isClickable) {
                itemBinding.itemLayout.foregroundCompat =
                    itemBinding.itemLayout.context.getDrawableCompat(
                        R.drawable.lightning_card_item_foreground_16dp
                    )
                val clickHandler = View.OnClickListener {
                    it.performTickHaptic()
                    onClickListener!!.invoke(it)
                }
                itemBinding.itemLayout.setOnClickListener(clickHandler)
                itemBinding.text.setOnClickListener(clickHandler)
            } else {
                itemBinding.itemLayout.foregroundCompat = null
                itemBinding.itemLayout.setOnClickListener(null)
                itemBinding.itemLayout.isClickable = false
                itemBinding.text.setOnClickListener(null)
            }
            return itemBinding.text
        }

        fun addItemView(
            @StringRes hintRes: Int,
            text: String,
            onClickListener: ((View) -> Unit)? = null
        ): TextView = addItemView(linearLayout.context.getString(hintRes), text, onClickListener)

        fun build() {
            scrapViews.clear()
        }
    }
}
