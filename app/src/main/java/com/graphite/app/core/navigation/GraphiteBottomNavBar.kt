package com.graphite.app.core.navigation

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.graphite.app.core.theme.G2SquircleCornerShape
import com.graphite.app.core.theme.GraphiteBlack
import com.graphite.app.core.theme.GraphiteOrange

enum class NavigationTab {
    RECENT,
    BOOKSHELF,
    ME,
    NOTESHELF
}

/**
 * Compact collapsible navigation button anchored at bottom-right (below the + FAB).
 * Clicking opens a floating dropdown box containing Recent, Bookshelf, Notes, and Me.
 */
@Composable
fun GraphiteFloatingNavDropdown(
    selectedTab: NavigationTab,
    onTabSelected: (NavigationTab) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }

    val activeIcon: ImageVector = when (selectedTab) {
        NavigationTab.RECENT -> Icons.Filled.MenuBook
        NavigationTab.BOOKSHELF -> Icons.Filled.Book
        NavigationTab.NOTESHELF -> Icons.Filled.EditNote
        NavigationTab.ME -> Icons.Filled.Person
    }

    val bubbleShape = remember { G2SquircleCornerShape(16.dp) }
    val menuShape = remember { G2SquircleCornerShape(18.dp) }

    Box(modifier = modifier) {
        Surface(
            onClick = { expanded = !expanded },
            shape = bubbleShape,
            color = Color(0xFF141418).copy(alpha = 0.88f),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
            modifier = Modifier
                .size(width = 56.dp, height = 44.dp)
                .shadow(10.dp, bubbleShape)
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = activeIcon,
                    contentDescription = "Switch Navigation Tab",
                    tint = GraphiteOrange,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(2.dp))
                Icon(
                    imageVector = if (expanded) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
                    contentDescription = null,
                    tint = Color(0xFFCCCCCC),
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            offset = DpOffset(x = (-4).dp, y = (-8).dp),
            shape = menuShape,
            containerColor = Color(0xFF18181D).copy(alpha = 0.96f),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
        ) {
            val navItems = listOf(
                Triple(NavigationTab.RECENT, "Recent", Pair(Icons.Filled.MenuBook, Icons.Outlined.MenuBook)),
                Triple(NavigationTab.BOOKSHELF, "Bookshelf", Pair(Icons.Filled.Book, Icons.Outlined.Book)),
                Triple(NavigationTab.NOTESHELF, "Notes", Pair(Icons.Filled.EditNote, Icons.Outlined.EditNote)),
                Triple(NavigationTab.ME, "Me", Pair(Icons.Filled.Person, Icons.Outlined.Person))
            )

            navItems.forEach { (tab, label, icons) ->
                val isSelected = selectedTab == tab
                DropdownMenuItem(
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.padding(horizontal = 4.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(G2SquircleCornerShape(10.dp))
                                    .background(if (isSelected) GraphiteOrange.copy(alpha = 0.2f) else Color.Transparent),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isSelected) icons.first else icons.second,
                                    contentDescription = label,
                                    tint = if (isSelected) GraphiteOrange else Color(0xFFBBBBBB),
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                            Text(
                                text = label,
                                color = if (isSelected) GraphiteOrange else Color.White,
                                fontSize = 14.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onTabSelected(tab)
                    }
                )
            }
        }
    }
}

@Composable
fun GraphiteBottomNavBar(
    selectedTab: NavigationTab,
    onTabSelected: (NavigationTab) -> Unit,
    modifier: Modifier = Modifier
) {
    NavigationBar(
        modifier = modifier
            .fillMaxWidth()
            .background(GraphiteBlack),
        containerColor = GraphiteBlack,
        tonalElevation = 0.dp
    ) {
        NavigationBarItem(
            selected = selectedTab == NavigationTab.RECENT,
            onClick = { onTabSelected(NavigationTab.RECENT) },
            icon = {
                Icon(
                    imageVector = if (selectedTab == NavigationTab.RECENT) Icons.Filled.MenuBook else Icons.Outlined.MenuBook,
                    contentDescription = "Recent"
                )
            },
            label = { Text("Recent", fontSize = 11.sp) },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = GraphiteOrange,
                selectedTextColor = GraphiteOrange,
                unselectedIconColor = Color(0xFF888888),
                unselectedTextColor = Color(0xFF888888),
                indicatorColor = Color.Transparent
            )
        )

        NavigationBarItem(
            selected = selectedTab == NavigationTab.BOOKSHELF,
            onClick = { onTabSelected(NavigationTab.BOOKSHELF) },
            icon = {
                Icon(
                    imageVector = if (selectedTab == NavigationTab.BOOKSHELF) Icons.Filled.Book else Icons.Outlined.Book,
                    contentDescription = "Bookshelf"
                )
            },
            label = { Text("Bookshelf", fontSize = 11.sp) },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = GraphiteOrange,
                selectedTextColor = GraphiteOrange,
                unselectedIconColor = Color(0xFF888888),
                unselectedTextColor = Color(0xFF888888),
                indicatorColor = Color.Transparent
            )
        )

        NavigationBarItem(
            selected = selectedTab == NavigationTab.NOTESHELF,
            onClick = { onTabSelected(NavigationTab.NOTESHELF) },
            icon = {
                Icon(
                    imageVector = if (selectedTab == NavigationTab.NOTESHELF) Icons.Filled.EditNote else Icons.Outlined.EditNote,
                    contentDescription = "Noteshelf"
                )
            },
            label = { Text("Notes", fontSize = 11.sp) },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = GraphiteOrange,
                selectedTextColor = GraphiteOrange,
                unselectedIconColor = Color(0xFF888888),
                unselectedTextColor = Color(0xFF888888),
                indicatorColor = Color.Transparent
            )
        )

        NavigationBarItem(
            selected = selectedTab == NavigationTab.ME,
            onClick = { onTabSelected(NavigationTab.ME) },
            icon = {
                Icon(
                    imageVector = if (selectedTab == NavigationTab.ME) Icons.Filled.Person else Icons.Outlined.Person,
                    contentDescription = "Me"
                )
            },
            label = { Text("Me", fontSize = 11.sp) },
            colors = NavigationBarItemDefaults.colors(
                selectedIconColor = GraphiteOrange,
                selectedTextColor = GraphiteOrange,
                unselectedIconColor = Color(0xFF888888),
                unselectedTextColor = Color(0xFF888888),
                indicatorColor = Color.Transparent
            )
        )
    }
}
