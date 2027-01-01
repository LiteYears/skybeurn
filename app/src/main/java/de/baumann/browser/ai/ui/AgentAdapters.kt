package de.baumann.browser.ai.ui

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import de.baumann.browser.R
import de.baumann.browser.ai.model.AgentStep
import de.baumann.browser.ai.model.ChatMessage
import de.baumann.browser.ai.model.MessageRole
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.security.VaultAccountSummary

class ChatMessageAdapter : RecyclerView.Adapter<ChatMessageAdapter.VH>() {

    private var items: List<ChatMessage> = emptyList()

    fun submit(next: List<ChatMessage>) {
        val oldItems = items
        if (next == oldItems) return
        val oldSize = oldItems.size
        items = next
        if (oldSize > 0 && next.size == oldSize + 1 && next.subList(0, oldSize) == oldItems) {
            notifyItemInserted(oldSize)
        } else {
            notifyDataSetChanged()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_sky_message, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val msg = items[position]
        val ctx = holder.itemView.context
        holder.body.text = msg.text
        holder.body.maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.82f).toInt()

        when (msg.role) {
            MessageRole.USER -> {
                holder.root.gravity = Gravity.END
                holder.role.text = "YOU"
                holder.body.setBackgroundResource(R.drawable.bg_sky_bubble_user)
                holder.body.setTextColor(ContextCompat.getColor(ctx, R.color.skyVoid))
            }
            MessageRole.AGENT -> {
                holder.root.gravity = Gravity.START
                holder.role.text = "SKYBROWSER AI"
                holder.body.setBackgroundResource(R.drawable.bg_sky_bubble_agent)
                holder.body.setTextColor(ContextCompat.getColor(ctx, R.color.skyTextPrimary))
            }
            MessageRole.SYSTEM -> {
                holder.root.gravity = Gravity.CENTER_HORIZONTAL
                holder.role.text = "SYSTEM"
                holder.body.setBackgroundResource(R.drawable.bg_sky_input)
                holder.body.setTextColor(ContextCompat.getColor(ctx, R.color.skyTextSecondary))
            }
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val root: LinearLayout = view.findViewById(R.id.msg_root)
        val role: TextView = view.findViewById(R.id.msg_role)
        val body: TextView = view.findViewById(R.id.msg_body)
    }
}

class AgentStepAdapter : RecyclerView.Adapter<AgentStepAdapter.VH>() {

    private var items: List<AgentStep> = emptyList()

    fun submit(next: List<AgentStep>) {
        if (next == items) return
        items = next
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_sky_step, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val step = items[position]
        val ctx = holder.itemView.context
        val radius = 7f * ctx.resources.displayMetrics.density

        holder.index.text = "#${step.index}"
        holder.surface.text = step.surface.name
        holder.surface.background = GradientDrawable().apply {
            cornerRadius = radius
            setColor(ContextCompat.getColor(ctx, R.color.skySurfaceHover))
        }
        holder.action.text = step.actionName
        holder.duration.text = "${step.durationMs}ms"
        holder.result.text = step.resultSummary

        if (step.arguments.isNotEmpty()) {
            holder.args.visibility = View.VISIBLE
            holder.args.text = step.arguments.entries.joinToString(", ") { "${it.key}=${it.value}" }
        } else {
            holder.args.visibility = View.GONE
        }

        val (badgeText, bgColor, fgColor) = when (step.verificationStatus) {
            VerificationStatus.VERIFIED -> Triple(
                "✓ VERIFIED · ${step.verificationDetail}",
                R.color.skySuccessBg,
                R.color.skySuccess
            )
            VerificationStatus.UNVERIFIED -> Triple(
                "⚠ UNVERIFIED · ${step.verificationDetail}",
                R.color.skyWarningBg,
                R.color.skyWarning
            )
            VerificationStatus.FAILED -> Triple(
                "✗ FAILED · ${step.verificationDetail}",
                R.color.skyErrorBg,
                R.color.skyError
            )
            VerificationStatus.SKIPPED -> Triple(
                "• SKIPPED · ${step.verificationDetail}",
                R.color.skySurfaceHover,
                R.color.skyTextSecondary
            )
            VerificationStatus.PENDING -> Triple(
                "… VERIFYING",
                R.color.skySurfaceHover,
                R.color.skyAccentDark
            )
        }
        holder.verify.text = badgeText
        holder.verify.background = GradientDrawable().apply {
            cornerRadius = radius
            setColor(ContextCompat.getColor(ctx, bgColor))
        }
        holder.verify.setTextColor(ContextCompat.getColor(ctx, fgColor))
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val index: TextView = view.findViewById(R.id.step_index)
        val surface: TextView = view.findViewById(R.id.step_surface)
        val action: TextView = view.findViewById(R.id.step_action)
        val duration: TextView = view.findViewById(R.id.step_duration)
        val args: TextView = view.findViewById(R.id.step_args)
        val result: TextView = view.findViewById(R.id.step_result)
        val verify: TextView = view.findViewById(R.id.step_verify)
    }
}

class VaultEntryAdapter(
    private val onEdit: (VaultAccountSummary) -> Unit,
    private val onDelete: (VaultAccountSummary) -> Unit
) : RecyclerView.Adapter<VaultEntryAdapter.VH>() {

    private var items: List<VaultAccountSummary> = emptyList()

    fun submit(next: List<VaultAccountSummary>) {
        if (next == items) return
        items = next
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_sky_vault_entry, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = items[position]
        val ctx = holder.itemView.context
        val radius = 6f * ctx.resources.displayMetrics.density

        val letter = entry.label.firstOrNull { it.isLetterOrDigit() }
            ?: entry.domain.firstOrNull { it.isLetterOrDigit() }
            ?: '?'
        holder.monogram.text = letter.uppercaseChar().toString()
        holder.label.text = entry.label
        holder.domain.text = entry.domain
        holder.username.text = "${entry.maskedUsername}  ·  ••••••"

        if (entry.isSessionOnly) {
            holder.modeBadge.text = "SESSION"
            holder.modeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.skyWarning))
            holder.modeBadge.background = GradientDrawable().apply {
                cornerRadius = radius
                setColor(ContextCompat.getColor(ctx, R.color.skyWarningBg))
            }
            holder.editBtn.visibility = View.GONE
        } else {
            holder.modeBadge.text = "ENCRYPTED"
            holder.modeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.skySuccess))
            holder.modeBadge.background = GradientDrawable().apply {
                cornerRadius = radius
                setColor(ContextCompat.getColor(ctx, R.color.skySuccessBg))
            }
            holder.editBtn.visibility = View.VISIBLE
            holder.editBtn.setOnClickListener { onEdit(entry) }
        }

        holder.deleteBtn.setOnClickListener { onDelete(entry) }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val monogram: TextView = view.findViewById(R.id.vault_monogram)
        val label: TextView = view.findViewById(R.id.vault_label)
        val modeBadge: TextView = view.findViewById(R.id.vault_mode_badge)
        val domain: TextView = view.findViewById(R.id.vault_domain)
        val username: TextView = view.findViewById(R.id.vault_username)
        val editBtn: ImageButton = view.findViewById(R.id.vault_btn_edit)
        val deleteBtn: ImageButton = view.findViewById(R.id.vault_btn_delete)
    }
}
