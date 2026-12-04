/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package com.lightning.files.storage

import android.app.Activity
import android.os.Bundle
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import com.lightning.files.R
import com.lightning.files.databinding.EditWebdavServerFragmentBinding
import com.lightning.files.provider.webdav.client.AccessTokenAuthentication
import com.lightning.files.provider.webdav.client.Authority
import com.lightning.files.provider.webdav.client.NoneAuthentication
import com.lightning.files.provider.webdav.client.PasswordAuthentication
import com.lightning.files.provider.webdav.client.Protocol
import com.lightning.files.ui.UnfilteredArrayAdapter
import com.lightning.files.util.ActionState
import com.lightning.files.util.ParcelableArgs
import com.lightning.files.util.args
import com.lightning.files.util.fadeToVisibilityUnsafe
import com.lightning.files.util.finish
import com.lightning.files.util.getTextArray
import com.lightning.files.util.hideTextInputLayoutErrorOnTextChange
import com.lightning.files.util.isReady
import com.lightning.files.util.setResult
import com.lightning.files.util.showToast
import com.lightning.files.util.takeIfNotEmpty
import com.lightning.files.util.viewModels
import java.net.URI

class EditWebDavServerFragment : Fragment() {
    private val args by args<Args>()

    private val viewModel by viewModels { { EditWebDavServerViewModel() } }

    private lateinit var binding: EditWebdavServerFragmentBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        lifecycleScope.launchWhenStarted {
            launch { viewModel.connectState.collect { onConnectStateChanged(it) } }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        EditWebdavServerFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val activity = requireActivity() as AppCompatActivity
        activity.lifecycleScope.launchWhenCreated {
            activity.setSupportActionBar(binding.toolbar)
            activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
            activity.setTitle(
                if (args.server != null) {
                    R.string.storage_edit_webdav_server_title_edit
                } else {
                    R.string.storage_edit_webdav_server_title_add
                }
            )
        }

        binding.hostEdit.hideTextInputLayoutErrorOnTextChange(binding.hostLayout)
        binding.hostEdit.doAfterTextChanged { updateNamePlaceholder() }
        binding.portEdit.hideTextInputLayoutErrorOnTextChange(binding.portLayout)
        binding.portEdit.doAfterTextChanged { updateNamePlaceholder() }
        binding.pathEdit.doAfterTextChanged { updateNamePlaceholder() }
        binding.protocolEdit.setAdapter(
            UnfilteredArrayAdapter(
                binding.protocolEdit.context, R.layout.dropdown_item,
                objects = getTextArray(R.array.storage_edit_webdav_server_protocol_entries)
            )
        )
        protocol = Protocol.DAVS
        binding.protocolEdit.doAfterTextChanged {
            updateNamePlaceholder()
            updatePortPlaceholder()
        }
        binding.authenticationTypeEdit.setAdapter(
            UnfilteredArrayAdapter(
                binding.authenticationTypeEdit.context, R.layout.dropdown_item,
                objects =
                    getTextArray(R.array.storage_edit_webdav_server_authentication_type_entries)
            )
        )
        authenticationType = AuthenticationType.PASSWORD
        binding.authenticationTypeEdit.doAfterTextChanged {
            onAuthenticationTypeChanged(authenticationType)
            updateNamePlaceholder()
        }
        binding.usernameEdit.hideTextInputLayoutErrorOnTextChange(binding.usernameLayout)
        binding.usernameEdit.doAfterTextChanged {
            if (activePreset == WebDavCloudPreset.NEXTCLOUD) {
                val user = binding.usernameEdit.text?.toString()?.trim().orEmpty()
                val nextPath = if (user.isNotEmpty()) {
                    "/remote.php/dav/files/$user/"
                } else {
                    "/remote.php/dav/files/"
                }
                if (binding.pathEdit.text?.toString() != nextPath) {
                    binding.pathEdit.setText(nextPath)
                }
            }
            updateNamePlaceholder()
        }
        setupPresetChips()
        binding.saveOrConnectAndAddButton.setText(
            if (args.server != null) {
                R.string.save
            } else {
                R.string.storage_edit_webdav_server_connect_and_add
            }
        )
        binding.saveOrConnectAndAddButton.setOnClickListener {
            if (args.server != null) {
                saveOrAdd()
            } else {
                connectAndAdd()
            }
        }
        binding.cancelButton.setOnClickListener { finish() }
        binding.removeOrAddButton.setText(
            if (args.server != null) R.string.remove else R.string.storage_edit_webdav_server_add
        )
        binding.removeOrAddButton.setOnClickListener {
            if (args.server != null) {
                remove()
            } else {
                saveOrAdd()
            }
        }

        if (savedInstanceState == null) {
            val server = args.server
            if (server != null) {
                val authority = server.authority
                binding.hostEdit.setText(authority.host)
                protocol = authority.protocol
                if (authority.port != protocol.defaultPort) {
                    binding.portEdit.setText(authority.port.toString())
                }
                when (val authentication = server.authentication) {
                    is PasswordAuthentication -> {
                        authenticationType = AuthenticationType.PASSWORD
                        binding.usernameEdit.setText(authority.username)
                        binding.passwordEdit.setText(authentication.password)
                    }
                    is AccessTokenAuthentication -> {
                        authenticationType = AuthenticationType.ACCESS_TOKEN
                        binding.accessTokenEdit.setText(authentication.accessToken)
                    }
                    is NoneAuthentication -> authenticationType = AuthenticationType.NONE
                }
                binding.pathEdit.setText(server.relativePath)
                binding.nameEdit.setText(server.customName)
            } else {
                val preset = args.preset
                val host = args.host
                if (preset != null) {
                    applyPreset(preset)
                } else if (host != null) {
                    binding.hostEdit.setText(host)
                }
            }
        }
    }

    private var activePreset: WebDavCloudPreset? = null

    private fun setupPresetChips() {
        val isEditing = args.server != null
        binding.presetLabel.isVisible = !isEditing
        binding.presetChipGroup.isVisible = !isEditing
        if (isEditing) {
            binding.presetGuideCard.isVisible = false
            return
        }
        binding.presetChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val preset = when (checkedId) {
                R.id.presetKoofrChip -> WebDavCloudPreset.KOOFR
                R.id.presetNextcloudChip -> WebDavCloudPreset.NEXTCLOUD
                R.id.presetPcloudUsChip -> WebDavCloudPreset.PCLOUD_US
                R.id.presetPcloudEuChip -> WebDavCloudPreset.PCLOUD_EU
                else -> null
            }
            applyPreset(preset, fromChip = true)
        }
    }

    private fun applyPreset(preset: WebDavCloudPreset?, fromChip: Boolean = false) {
        activePreset = preset
        if (!fromChip) {
            val chipId = when (preset) {
                WebDavCloudPreset.KOOFR -> R.id.presetKoofrChip
                WebDavCloudPreset.NEXTCLOUD -> R.id.presetNextcloudChip
                WebDavCloudPreset.PCLOUD_US -> R.id.presetPcloudUsChip
                WebDavCloudPreset.PCLOUD_EU -> R.id.presetPcloudEuChip
                null -> R.id.presetCustomChip
            }
            binding.presetChipGroup.check(chipId)
        }
        when (preset) {
            WebDavCloudPreset.KOOFR -> {
                protocol = Protocol.DAVS
                authenticationType = AuthenticationType.PASSWORD
                binding.hostEdit.setText("app.koofr.net")
                binding.portEdit.setText("")
                binding.pathEdit.setText("/dav/Koofr")
                binding.nameEdit.setText(R.string.webdav_preset_koofr)
                binding.presetGuideText.setText(R.string.webdav_preset_guide_koofr)
                binding.presetGuideCard.isVisible = true
            }
            WebDavCloudPreset.NEXTCLOUD -> {
                protocol = Protocol.DAVS
                authenticationType = AuthenticationType.PASSWORD
                binding.hostEdit.setText("")
                binding.portEdit.setText("")
                val user = binding.usernameEdit.text?.toString()?.trim().orEmpty()
                binding.pathEdit.setText(
                    if (user.isNotEmpty()) "/remote.php/dav/files/$user/" else "/remote.php/dav/files/"
                )
                binding.nameEdit.setText("Nextcloud")
                binding.presetGuideText.setText(R.string.webdav_preset_guide_nextcloud)
                binding.presetGuideCard.isVisible = true
            }
            WebDavCloudPreset.PCLOUD_US -> {
                protocol = Protocol.DAVS
                authenticationType = AuthenticationType.PASSWORD
                binding.hostEdit.setText("webdav.pcloud.com")
                binding.portEdit.setText("")
                binding.pathEdit.setText("/")
                binding.nameEdit.setText(R.string.webdav_preset_pcloud_us)
                binding.presetGuideText.setText(R.string.webdav_preset_guide_pcloud_us)
                binding.presetGuideCard.isVisible = true
            }
            WebDavCloudPreset.PCLOUD_EU -> {
                protocol = Protocol.DAVS
                authenticationType = AuthenticationType.PASSWORD
                binding.hostEdit.setText("ewebdav.pcloud.com")
                binding.portEdit.setText("")
                binding.pathEdit.setText("/")
                binding.nameEdit.setText(R.string.webdav_preset_pcloud_eu)
                binding.presetGuideText.setText(R.string.webdav_preset_guide_pcloud_eu)
                binding.presetGuideCard.isVisible = true
            }
            null -> {
                binding.presetGuideCard.isVisible = false
            }
        }
        updateNamePlaceholder()
        updatePortPlaceholder()
    }

    private fun updateNamePlaceholder() {
        val host = binding.hostEdit.text.toString().takeIfNotEmpty()
        val port = binding.portEdit.text.toString().takeIfNotEmpty()?.toIntOrNull()
            ?: protocol.defaultPort
        val path = binding.pathEdit.text.toString().trim()
        val username = if (authenticationType == AuthenticationType.PASSWORD) {
            binding.usernameEdit.text.toString()
        } else {
            ""
        }
        binding.nameLayout.placeholderText = if (host != null) {
            val authority = Authority(protocol, host, port, username)
            if (path.isNotEmpty()) "$authority/$path" else authority.toString()
        } else {
            getString(R.string.storage_edit_webdav_server_name_placeholder)
        }
    }

    private fun updatePortPlaceholder() {
        binding.portLayout.placeholderText = protocol.defaultPort.toString()
    }

    private var protocol: Protocol
        get() {
            val adapter = binding.protocolEdit.adapter
            val items = List(adapter.count) { adapter.getItem(it) as CharSequence }
            val selectedItem = binding.protocolEdit.text
            val selectedIndex = items.indexOfFirst { TextUtils.equals(it, selectedItem) }
            return Protocol.entries[selectedIndex]
        }
        set(value) {
            val adapter = binding.protocolEdit.adapter
            val item = adapter.getItem(value.ordinal) as CharSequence
            binding.protocolEdit.setText(item, false)
        }

    private var authenticationType: AuthenticationType
        get() {
            val adapter = binding.authenticationTypeEdit.adapter
            val items = List(adapter.count) { adapter.getItem(it) as CharSequence }
            val selectedItem = binding.authenticationTypeEdit.text
            val selectedIndex = items.indexOfFirst { TextUtils.equals(it, selectedItem) }
            return AuthenticationType.entries[selectedIndex]
        }
        set(value) {
            val adapter = binding.authenticationTypeEdit.adapter
            val item = adapter.getItem(value.ordinal) as CharSequence
            binding.authenticationTypeEdit.setText(item, false)
            onAuthenticationTypeChanged(value)
        }

    private fun onAuthenticationTypeChanged(authenticationType: AuthenticationType) {
        binding.passwordAuthenticationLayout.isVisible =
            authenticationType == AuthenticationType.PASSWORD
        binding.accessTokenLayout.isVisible = authenticationType == AuthenticationType.ACCESS_TOKEN
    }

    private fun saveOrAdd() {
        val server = getServerOrSetError() ?: return
        Storages.addOrReplace(server)
        setResult(Activity.RESULT_OK)
        finish()
    }

    private fun connectAndAdd() {
        if (!viewModel.connectState.value.isReady) {
            return
        }
        val server = getServerOrSetError() ?: return
        viewModel.connect(server)
    }

    private fun onConnectStateChanged(state: ActionState<WebDavServer, Unit>) {
        when (state) {
            is ActionState.Ready, is ActionState.Running -> {
                val isConnecting = state is ActionState.Running
                binding.progress.fadeToVisibilityUnsafe(isConnecting)
                binding.scrollView.fadeToVisibilityUnsafe(!isConnecting)
                binding.saveOrConnectAndAddButton.isEnabled = !isConnecting
                binding.removeOrAddButton.isEnabled = !isConnecting
            }
            is ActionState.Success -> {
                Storages.addOrReplace(state.argument)
                setResult(Activity.RESULT_OK)
                finish()
            }
            is ActionState.Error -> {
                val throwable = state.throwable
                throwable.printStackTrace()
                showToast(throwable.toString())
                viewModel.finishConnecting()
            }
        }
    }

    private fun remove() {
        Storages.remove(args.server!!)
        setResult(Activity.RESULT_OK)
        finish()
    }

    private fun getServerOrSetError(): WebDavServer? {
        var errorEdit: TextInputEditText? = null
        val host = binding.hostEdit.text.toString().takeIfNotEmpty()
            ?.let { URI::class.canonicalizeHost(it) }
        if (host == null) {
            binding.hostLayout.error = getString(R.string.storage_edit_webdav_server_host_error_empty)
            if (errorEdit == null) {
                errorEdit = binding.hostEdit
            }
        } else if (!URI::class.isValidHost(host)) {
            binding.hostLayout.error =
                getString(R.string.storage_edit_webdav_server_host_error_invalid)
            if (errorEdit == null) {
                errorEdit = binding.hostEdit
            }
        }
        val port = binding.portEdit.text.toString().takeIfNotEmpty()
            .let { if (it != null) it.toIntOrNull() else protocol.defaultPort }
        if (port == null) {
            binding.portLayout.error =
                getString(R.string.storage_edit_webdav_server_port_error_invalid)
            if (errorEdit == null) {
                errorEdit = binding.portEdit
            }
        }
        val path = binding.pathEdit.text.toString().trim()
        val name = binding.nameEdit.text.toString().takeIfNotEmpty()
        val (username, authentication) = when (authenticationType) {
            AuthenticationType.PASSWORD -> {
                val username = binding.usernameEdit.text.toString().takeIfNotEmpty()
                if (username == null) {
                    binding.usernameLayout.error =
                        getString(R.string.storage_edit_webdav_server_username_error_empty)
                    if (errorEdit == null) {
                        errorEdit = binding.usernameEdit
                    }
                }
                val password = binding.passwordEdit.text.toString()
                username to PasswordAuthentication(password)
            }
            AuthenticationType.ACCESS_TOKEN -> {
                val accessToken = binding.accessTokenEdit.text.toString().takeIfNotEmpty()
                if (accessToken == null) {
                    binding.accessTokenLayout.error =
                        getString(R.string.storage_edit_webdav_server_access_token_error_empty)
                    if (errorEdit == null) {
                        errorEdit = binding.accessTokenEdit
                    }
                }
                "" to accessToken?.let { AccessTokenAuthentication(it) }
            }
            AuthenticationType.NONE -> "" to NoneAuthentication
        }
        if (errorEdit != null) {
            errorEdit.requestFocus()
            return null
        }
        val authority = Authority(protocol, host!!, port!!, username!!)
        return WebDavServer(args.server?.id, name, authority, authentication!!, path)
    }

    @Parcelize
    class Args(
        val server: WebDavServer? = null,
        val host: String? = null,
        val preset: WebDavCloudPreset? = null
    ) : ParcelableArgs

    enum class WebDavCloudPreset {
        KOOFR,
        NEXTCLOUD,
        PCLOUD_US,
        PCLOUD_EU
    }

    private enum class AuthenticationType {
        PASSWORD,
        ACCESS_TOKEN,
        NONE
    }
}
